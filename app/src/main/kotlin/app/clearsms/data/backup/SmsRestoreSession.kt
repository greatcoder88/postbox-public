package app.clearsms.data.backup

import android.content.Context
import app.clearsms.data.db.ClearSmsDatabase
import java.util.UUID

/**
 * Experimental SMS-only orchestration; it is not connected to any user-facing
 * restore path. The caller must keep the staged backup and recovery guard until
 * ALL app metadata and settings are reconciled and completion is durable.
 */
internal class SmsRestoreSession(
    private val context: Context,
    private val database: ClearSmsDatabase,
    private val journal: SmsRestoreJournal,
) {
    internal data class Progress(
        val processed: Int,
        val total: Int,
        val linked: Int,
        val inserted: Int,
        val deferred: Int,
    )

    internal data class Outcome(
        val linked: Int,
        val inserted: Int,
        val deferred: Int,
        val needsReview: Boolean,
        /** backup-local message id -> target Room message id */
        val localIds: Map<Long, Long>,
        /** Subset of deferred rows that lacked a verified SMS type/direction. */
        val unknownDirection: Int = 0,
        /** Backup-local ids that were deferred instead of guessed or duplicated. */
        val deferredBackupIds: List<Long> = emptyList(),
        /** Journal rows still PENDING or APPLIED (not yet LINKED) after this run. */
        val unfinishedJournalRows: List<SmsRestoreJournal.Record> = emptyList(),
        /** Count of inserted/resumed rows where the phone's SMS provider overrode -1 with a default SIM. */
        val providerAssignedSim: Int = 0,
        /** Subset of deferred rows skipped due to duplicate/ambiguous matches. */
        val deferredDuplicate: Int = 0,
        /** Subset of deferred rows skipped because the message is deleted locally. */
        val deferredDeleted: Int = 0,
        /** Subset of deferred rows skipped due to MMS, invalid type, or existing-row conflict. */
        val deferredConflict: Int = 0,
    )

    internal suspend fun apply(
        work: UUID,
        messages: List<MessageBackup>,
        onProgress: suspend (Progress) -> Unit = {},
    ): Outcome =
        SmsRestoreCoordinator.withRestore {
            require(messages.all { it.id > 0 }) { "Invalid backup row id" }
            require(messages.map { it.id }.distinct().size == messages.size) { "Duplicate backup row id" }
            val byId = messages.associateBy { it.id }
            val rows = messages.map {
                SmsRestorePlanner.BackupRow(
                    it.id, SmsRestorePlanner.Key(it.sender, it.body, it.timestamp), it.smsType,
                )
            }
            val groups = rows.groupBy { it.key }
            val eligibleKeys = rows
                .filter { it.type != null && it.type in 1..2 }
                .map { it.key }
                .distinct()
            // Batch the initial provider snapshot in 400-timestamp chunks.
            // SmsProviderRestoreApplier still re-queries the exact key group
            // before any insert, and this session re-queries after any insert.
            val prefetched = SmsProviderSnapshot(context).read(eligibleKeys)
            val prefetchedByBodyDate = prefetched.groupBy { it.key.body to it.key.date }

            val applier = SmsProviderRestoreApplier(context, journal)
            val linker = RoomSmsRestoreLinker(database)
            val targetIds = mutableMapOf<Long, Long>()
            val deferredIds = mutableListOf<Long>()
            var linked = 0
            var inserted = 0
            var deferred = 0
            var unknownDirection = 0
            var providerAssignedSim = 0
            var deferredDuplicate = 0
            var deferredDeleted = 0
            var deferredConflict = 0
            val totalRows = rows.size
            if (totalRows > 0) {
                onProgress(Progress(0, totalRows, 0, 0, 0))
            }

            suspend fun emitProgress(processed: Int) {
                if (processed == 1 || processed == totalRows || processed % 25 == 0) {
                    onProgress(Progress(processed, totalRows, linked, inserted, deferred))
                }
            }

            fun outcome(needsReview: Boolean): Outcome = Outcome(
                linked = linked,
                inserted = inserted,
                deferred = deferred,
                needsReview = needsReview,
                localIds = targetIds.toMap(),
                unknownDirection = unknownDirection,
                deferredBackupIds = deferredIds.toList(),
                unfinishedJournalRows = journal.entriesForWork(work)
                    .filter { it.phase != SmsRestoreJournal.Phase.LINKED },
                providerAssignedSim = providerAssignedSim,
                deferredDuplicate = deferredDuplicate,
                deferredDeleted = deferredDeleted,
                deferredConflict = deferredConflict,
            )

            for ((index, row) in rows.withIndex()) {
                val processed = index + 1
                val message = byId.getValue(row.id)
                // Format-1 rows lack a reliable SMS/MMS discriminator as well as
                // direction. Never turn a legacy MMS or unknown direction into SMS.
                if (row.type == null || row.type !in 1..2) {
                    deferred++
                    deferredIds.add(row.id)
                    if (row.type == null) unknownDirection++ else deferredConflict++
                    emitProgress(processed)
                    continue
                }
                // Check local tombstones and collisions before any provider write.
                // Defer the conflicting row so one deleted/MMS/duplicate message
                // never aborts a full restore of thousands of other messages.
                val candidates = database.messageDao().restoreCandidates(message.sender, message.body, message.timestamp)
                if (candidates.size > 1 || candidates.any {
                        it.deletedAt != null || it.systemMmsId != null || it.mmsStatus != null ||
                            it.mmsRecipients != null || it.attachmentKinds != null
                    }) {
                    deferred++
                    deferredIds.add(row.id)
                    when {
                        candidates.any { it.deletedAt != null } -> deferredDeleted++
                        candidates.size > 1 -> deferredDuplicate++
                        else -> deferredConflict++
                    }
                    emitProgress(processed)
                    continue
                }
                val result = applier.apply(
                    work,
                    row,
                    groups.getValue(row.key),
                    message.isRead,
                    message.sourceDateSent,
                    prefetchedSnapshot = prefetchedByBodyDate[row.key.body to row.key.date].orEmpty(),
                )
                val providerId: Long
                val providerType: Int
                when (result) {
                    is SmsProviderRestoreApplier.Result.Existing -> {
                        providerId = result.providerId
                        providerType = result.type
                    }
                    is SmsProviderRestoreApplier.Result.Applied -> {
                        providerId = result.providerId
                        providerType = result.type
                    }
                    is SmsProviderRestoreApplier.Result.Linked -> {
                        providerId = result.providerId
                        providerType = result.type
                    }
                    is SmsProviderRestoreApplier.Result.Deferred -> {
                        deferred++
                        deferredIds.add(row.id)
                        when (result.reason) {
                            SmsRestorePlanner.Reason.UNKNOWN_DIRECTION -> unknownDirection++
                            SmsRestorePlanner.Reason.AMBIGUOUS_MATCH -> deferredDuplicate++
                            SmsRestorePlanner.Reason.INVALID_TYPE -> deferredConflict++
                        }
                        emitProgress(processed)
                        continue
                    }
                    SmsProviderRestoreApplier.Result.ReviewRequired ->
                        return@withRestore outcome(needsReview = true)
                }
                // Avoid 16,000 redundant per-row IPC queries for already-existing
                // rows found in the batched snapshot; still verify live after any
                // insert/resume or if an existing match arrived after the prefetch.
                val matching =
                    if (result is SmsProviderRestoreApplier.Result.Existing) {
                        prefetchedByBodyDate[row.key.body to row.key.date].orEmpty()
                            .filter { it.key == row.key }
                            .ifEmpty { SmsProviderSnapshot(context).read(listOf(row.key)).filter { it.key == row.key } }
                    } else {
                        SmsProviderSnapshot(context).read(listOf(row.key)).filter { it.key == row.key }
                    }
                val verified = matching.singleOrNull()?.takeIf { it.id == providerId && it.type == providerType }
                    ?: return@withRestore outcome(needsReview = true)
                // Preserve messages when an OEM provider overrides unknown SIM.
                // Surface the count: Android and other apps may still display its
                // unverified SIM. Do not copy the value into Room during restore.
                val wasRestoredInsert = result is SmsProviderRestoreApplier.Result.Applied ||
                    result is SmsProviderRestoreApplier.Result.Linked
                val linkSubscriptionId =
                    if (wasRestoredInsert && verified.subscriptionId != null) {
                        providerAssignedSim++
                        null
                    } else {
                        verified.subscriptionId
                    }
                when (val local = linker.link(
                    message, providerId, providerType, verified.threadId, linkSubscriptionId,
                )) {
                    is RoomSmsRestoreLinker.Result.Linked -> {
                        if (result is SmsProviderRestoreApplier.Result.Applied) journal.markLinked(work, row.id)
                        targetIds[row.id] = local.localId
                        linked++
                        if (result is SmsProviderRestoreApplier.Result.Applied && result.insertedNow) inserted++
                    }
                    RoomSmsRestoreLinker.Result.ReviewRequired -> {
                        // Never abort the entire restore over a single existing-row
                        // conflict (e.g. SIM mismatch or deleted tombstone). Only stop
                        // for review when an insert we actually wrote cannot be linked.
                        if (result is SmsProviderRestoreApplier.Result.Existing) {
                            deferred++
                            deferredIds.add(row.id)
                            deferredConflict++
                            emitProgress(processed)
                            continue
                        }
                        return@withRestore outcome(needsReview = true)
                    }
                }
                emitProgress(processed)
            }
            outcome(needsReview = false)
        }
}
