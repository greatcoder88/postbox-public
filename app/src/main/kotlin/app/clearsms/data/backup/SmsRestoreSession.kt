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
        /** PostBox-only rows (e.g. scheduled drafts/MMS/legacy) linked or saved in Room only. */
        val roomOnly: Int = 0,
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
            val snapshotReader = SmsProviderSnapshot(context)
            // Establish an immutable empty-provider baseline once per work item.
            // Duplicate backup groups are only inserted when this baseline is
            // proven AND every visible provider copy belongs to this restore.
            val emptyBaselineProven =
                if (groups.values.any { g -> g.size > 1 && g.all { it.type != null && it.type in 1..2 } }) {
                    journal.recordEmptyBaseline(work, snapshotReader.visibleStoreIsEmpty())
                } else {
                    false
                }
            // Batch the initial provider snapshot in 400-timestamp chunks.
            // SmsProviderRestoreApplier still re-queries the exact key group
            // before any insert, and this session re-queries after any insert.
            val prefetched = snapshotReader.read(eligibleKeys)
            val prefetchedByBodyDate = prefetched.groupBy { it.key.body to it.key.date }

            val applier = SmsProviderRestoreApplier(context, journal)
            val linker = RoomSmsRestoreLinker(database)
            val targetIds = mutableMapOf<Long, Long>()
            val deferredIds = mutableListOf<Long>()
            val handledDuplicateKeys = mutableSetOf<SmsRestorePlanner.Key>()
            var linked = 0
            var inserted = 0
            var deferred = 0
            var unknownDirection = 0
            var providerAssignedSim = 0
            var deferredDuplicate = 0
            var deferredDeleted = 0
            var deferredConflict = 0
            var roomOnly = 0
            var processedCount = 0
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
                roomOnly = roomOnly,
            )

            fun toPolicyPhase(phase: SmsRestoreJournal.Phase): SmsDuplicateGroupPolicy.Phase =
                when (phase) {
                    SmsRestoreJournal.Phase.PENDING -> SmsDuplicateGroupPolicy.Phase.PENDING
                    SmsRestoreJournal.Phase.APPLIED -> SmsDuplicateGroupPolicy.Phase.APPLIED
                    SmsRestoreJournal.Phase.LINKED -> SmsDuplicateGroupPolicy.Phase.LINKED
                }

            for (row in rows) {
                val group = groups.getValue(row.key)
                if (group.size > 1 && row.key in handledDuplicateKeys) continue

                // PostBox-only rows (scheduled drafts, MMS, legacy rows without a
                // verified Android SMS match) restore into Room only — never into
                // Android's shared SMS store.
                if (row.type == null) {
                    processedCount++
                    when (val local = linker.linkRoomOnly(byId.getValue(row.id))) {
                        is RoomSmsRestoreLinker.Result.Linked -> {
                            targetIds[row.id] = local.localId
                            linked++
                            roomOnly++
                        }
                        RoomSmsRestoreLinker.Result.ReviewRequired -> {
                            deferred++
                            deferredDeleted++
                            deferredIds.add(row.id)
                        }
                    }
                    emitProgress(processedCount)
                    continue
                }
                if (row.type !in 1..2) {
                    processedCount++
                    deferred++
                    deferredConflict++
                    deferredIds.add(row.id)
                    emitProgress(processedCount)
                    continue
                }

                // Restore identical duplicate groups safely when the restore
                // started from a proven empty SMS store and every visible copy
                // belongs to this work item's journal.
                if (group.size > 1 && emptyBaselineProven && group.all { it.type != null && it.type in 1..2 }) {
                    handledDuplicateKeys.add(row.key)
                    val backupIds = group.map { it.id }
                    val groupById = group.associateBy { it.id }
                    val localCandidates = database.messageDao().restoreCandidates(row.key.address, row.key.body, row.key.date)
                    if (localCandidates.any {
                            it.deletedAt != null || it.systemMmsId != null || it.mmsStatus != null ||
                                it.mmsRecipients != null || it.attachmentKinds != null
                        }) {
                        val isDeleted = localCandidates.any { it.deletedAt != null }
                        for (dup in group) {
                            processedCount++
                            deferred++
                            deferredIds.add(dup.id)
                            if (isDeleted) deferredDeleted++ else deferredConflict++
                            emitProgress(processedCount)
                        }
                        continue
                    }

                    var groupComplete = false
                    var groupReview = false
                    while (!groupComplete && !groupReview) {
                        val liveRows = snapshotReader.read(listOf(row.key))
                        val exactLive = liveRows.filter { it.key == row.key }
                        val hasCrossAddressCollision = liveRows.any { it.key != row.key }
                        val recorded = backupIds.mapNotNull { id ->
                            journal.entry(work, id)?.let {
                                SmsDuplicateGroupPolicy.JournalItem(id, toPolicyPhase(it.phase), it.providerId)
                            }
                        }
                        val decision =
                            if (hasCrossAddressCollision) {
                                SmsDuplicateGroupPolicy.Decision.Review
                            } else {
                                SmsDuplicateGroupPolicy.decide(
                                    backupIds = backupIds,
                                    providerIds = exactLive.map { it.id },
                                    recorded = recorded,
                                    emptyBaselineProven = true,
                                )
                            }
                        when (decision) {
                            is SmsDuplicateGroupPolicy.Decision.InsertNext -> {
                                val dupRow = groupById.getValue(decision.backupId)
                                val dupMsg = byId.getValue(decision.backupId)
                                val applied = applier.insertJournaledDuplicate(
                                    work, dupRow, dupMsg.isRead, dupMsg.sourceDateSent,
                                )
                                when (applied) {
                                    is SmsProviderRestoreApplier.Result.Applied -> {
                                        val verified = snapshotReader.read(listOf(dupRow.key))
                                            .firstOrNull { it.id == applied.providerId && it.key == dupRow.key && it.type == applied.type }
                                            ?: return@withRestore outcome(needsReview = true)
                                        val linkSub = if (verified.subscriptionId != null) {
                                            providerAssignedSim++
                                            null
                                        } else {
                                            null
                                        }
                                        when (val local = linker.link(
                                            dupMsg, applied.providerId, applied.type, verified.threadId, linkSub,
                                            allowDuplicateProviderRow = true,
                                        )) {
                                            is RoomSmsRestoreLinker.Result.Linked -> {
                                                journal.markLinked(work, decision.backupId)
                                                targetIds[decision.backupId] = local.localId
                                                linked++
                                                if (applied.insertedNow) inserted++
                                                processedCount++
                                                emitProgress(processedCount)
                                            }
                                            RoomSmsRestoreLinker.Result.ReviewRequired ->
                                                return@withRestore outcome(needsReview = true)
                                        }
                                    }
                                    else -> return@withRestore outcome(needsReview = true)
                                }
                            }
                            is SmsDuplicateGroupPolicy.Decision.ResumeLink -> {
                                val dupRow = groupById.getValue(decision.backupId)
                                val dupMsg = byId.getValue(decision.backupId)
                                val verified = exactLive.firstOrNull { it.id == decision.providerId && it.type == dupRow.type }
                                    ?: return@withRestore outcome(needsReview = true)
                                if (verified.subscriptionId != null) providerAssignedSim++
                                when (val local = linker.link(
                                    dupMsg, decision.providerId, checkNotNull(dupRow.type), verified.threadId, null,
                                    allowDuplicateProviderRow = true,
                                )) {
                                    is RoomSmsRestoreLinker.Result.Linked -> {
                                        journal.markLinked(work, decision.backupId)
                                        targetIds[decision.backupId] = local.localId
                                        linked++
                                        processedCount++
                                        emitProgress(processedCount)
                                    }
                                    RoomSmsRestoreLinker.Result.ReviewRequired ->
                                        return@withRestore outcome(needsReview = true)
                                }
                            }
                            SmsDuplicateGroupPolicy.Decision.Complete -> {
                                // Ensure retry callers also receive targetIds for already-LINKED group rows.
                                for (dup in group) {
                                    if (dup.id in targetIds) continue
                                    val entry = journal.entry(work, dup.id) ?: continue
                                    val pid = entry.providerId ?: continue
                                    val verified = exactLive.firstOrNull { it.id == pid && it.type == dup.type }
                                        ?: return@withRestore outcome(needsReview = true)
                                    if (verified.subscriptionId != null) providerAssignedSim++
                                    when (val local = linker.link(
                                        byId.getValue(dup.id), pid, checkNotNull(dup.type), verified.threadId, null,
                                        allowDuplicateProviderRow = true,
                                    )) {
                                        is RoomSmsRestoreLinker.Result.Linked -> {
                                            targetIds[dup.id] = local.localId
                                            linked++
                                            processedCount++
                                            emitProgress(processedCount)
                                        }
                                        RoomSmsRestoreLinker.Result.ReviewRequired ->
                                            return@withRestore outcome(needsReview = true)
                                    }
                                }
                                groupComplete = true
                            }
                            SmsDuplicateGroupPolicy.Decision.Review -> {
                                if (recorded.any { it.phase == SmsDuplicateGroupPolicy.Phase.PENDING }) {
                                    return@withRestore outcome(needsReview = true)
                                }
                                for (dup in group) {
                                    if (dup.id in targetIds) continue
                                    processedCount++
                                    deferred++
                                    deferredDuplicate++
                                    deferredIds.add(dup.id)
                                    emitProgress(processedCount)
                                }
                                groupReview = true
                            }
                        }
                    }
                    continue
                }

                processedCount++
                val processed = processedCount
                val message = byId.getValue(row.id)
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
