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
    internal data class Outcome(
        val linked: Int,
        val inserted: Int,
        val deferred: Int,
        val needsReview: Boolean,
        /** backup-local message id -> target Room message id */
        val localIds: Map<Long, Long>,
    )

    internal suspend fun apply(work: UUID, messages: List<MessageBackup>): Outcome {
        require(messages.all { it.id > 0 }) { "Invalid backup row id" }
        require(messages.map { it.id }.distinct().size == messages.size) { "Duplicate backup row id" }
        val byId = messages.associateBy { it.id }
        val rows = messages.map {
            SmsRestorePlanner.BackupRow(
                it.id, SmsRestorePlanner.Key(it.sender, it.body, it.timestamp), it.smsType,
            )
        }
        val groups = rows.groupBy { it.key }
        val applier = SmsProviderRestoreApplier(context, journal)
        val linker = RoomSmsRestoreLinker(database)
        val targetIds = mutableMapOf<Long, Long>()
        var linked = 0
        var inserted = 0
        var deferred = 0

        for (row in rows) {
            val message = byId.getValue(row.id)
            // Format-1 rows lack a reliable SMS/MMS discriminator as well as
            // direction. Never turn a legacy MMS or unknown direction into SMS.
            if (row.type == null || row.type !in 1..2) {
                deferred++
                continue
            }
            // Check local tombstones and collisions before any provider write.
            // The linker rechecks inside a transaction after the write.
            val candidates = database.messageDao().restoreCandidates(message.sender, message.body, message.timestamp)
            if (candidates.size > 1 || candidates.any {
                    it.deletedAt != null || it.systemMmsId != null || it.mmsStatus != null ||
                        it.mmsRecipients != null || it.attachmentKinds != null
                }) {
                return Outcome(linked, inserted, deferred, true, targetIds.toMap())
            }
            val result = applier.apply(
                work, row, groups.getValue(row.key), message.isRead, message.sourceDateSent,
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
                    continue
                }
                SmsProviderRestoreApplier.Result.ReviewRequired ->
                    return Outcome(linked, inserted, deferred, true, targetIds.toMap())
            }
            // Re-read after the insert: do not link stale, missing or multiple
            // matching provider rows, and obtain the CURRENT phone's SIM id.
            val matching = SmsProviderSnapshot(context).read(listOf(row.key)).filter { it.key == row.key }
            val verified = matching.singleOrNull()?.takeIf { it.id == providerId && it.type == providerType }
                ?: return Outcome(linked, inserted, deferred, true, targetIds.toMap())
            // On an insert, a provider that silently assigns a SIM would
            // fabricate attribution. Stop for review instead of accepting it.
            if ((result is SmsProviderRestoreApplier.Result.Applied || result is SmsProviderRestoreApplier.Result.Linked) &&
                verified.subscriptionId != null) {
                return Outcome(linked, inserted, deferred, true, targetIds.toMap())
            }
            when (val local = linker.link(
                message, providerId, providerType, verified.threadId, verified.subscriptionId,
            )) {
                is RoomSmsRestoreLinker.Result.Linked -> {
                    if (result is SmsProviderRestoreApplier.Result.Applied) journal.markLinked(work, row.id)
                    targetIds[row.id] = local.localId
                    linked++
                    if (result is SmsProviderRestoreApplier.Result.Applied) inserted++
                }
                RoomSmsRestoreLinker.Result.ReviewRequired ->
                    return Outcome(linked, inserted, deferred, true, targetIds.toMap())
            }
        }
        return Outcome(linked, inserted, deferred, false, targetIds.toMap())
    }
}
