package app.clearsms.data.backup

import androidx.room.withTransaction
import app.clearsms.data.db.ClearSmsDatabase
import app.clearsms.data.db.MessageEntity
import app.clearsms.data.repository.SenderNormalizer
import app.clearsms.data.repository.ThreadIdentity

/**
 * Links one already-verified Android SMS row to Room without replacing the
 * current inbox. Backup-local ids and thread ids are not portable.
 *
 * This primitive is not wired to the restore worker until related finance,
 * reminders, recovery reporting and concurrency have been integrated.
 */
internal class RoomSmsRestoreLinker(private val database: ClearSmsDatabase) {
    internal sealed interface Result {
        data class Linked(val localId: Long, val created: Boolean) : Result
        data object ReviewRequired : Result
    }

    internal suspend fun link(
        message: MessageBackup,
        providerId: Long,
        providerType: Int,
        providerThreadId: Long? = null,
        verifiedProviderSubscriptionId: Int? = null,
        allowDuplicateProviderRow: Boolean = false,
    ): Result {
        require(verifiedProviderSubscriptionId == null || verifiedProviderSubscriptionId >= 0)
        require(providerId > 0 && providerType in 1..2) { "Invalid provider SMS identity" }
        if (message.smsType != null && message.smsType != providerType) return Result.ReviewRequired
        val dao = database.messageDao()
        return database.withTransaction {
            val linked = dao.getBySystemId(providerId)
            if (linked != null) {
                return@withTransaction if (linked.matches(message) &&
                    linked.deletedAt == null && linked.isOutgoing == (providerType == 2)
                ) {
                    if (linked.subscriptionId != null && verifiedProviderSubscriptionId != null &&
                        linked.subscriptionId != verifiedProviderSubscriptionId) return@withTransaction Result.ReviewRequired
                    if (linked.subscriptionId == null && verifiedProviderSubscriptionId != null) {
                        dao.update(linked.copy(subscriptionId = verifiedProviderSubscriptionId))
                    }
                    // Safe merge rule: keep the current row's category, subCategory,
                    // read state, and archived state because MessageEntity does not
                    // yet track whether a local category came from a user edit or
                    // auto-classification.
                    Result.Linked(linked.id, false)
                } else {
                    Result.ReviewRequired
                }
            }
            val candidates = dao.restoreCandidates(message.sender, message.body, message.timestamp)
            if (allowDuplicateProviderRow) {
                if (candidates.any {
                        it.deletedAt != null || it.systemMmsId != null || it.mmsStatus != null ||
                            it.mmsRecipients != null || it.attachmentKinds != null
                    }) return@withTransaction Result.ReviewRequired
                // When restoring a proven empty-provider duplicate group, each
                // provider _id owns its own Room row instead of collapsing.
            } else {
                if (candidates.size > 1) return@withTransaction Result.ReviewRequired
                val candidate = candidates.singleOrNull()
                if (candidate != null) {
                    if (candidate.deletedAt != null || candidate.systemSmsId != null ||
                        candidate.systemMmsId != null || candidate.mmsStatus != null ||
                        candidate.mmsRecipients != null || candidate.attachmentKinds != null
                    ) return@withTransaction Result.ReviewRequired
                    if (candidate.subscriptionId != null && verifiedProviderSubscriptionId != null &&
                        candidate.subscriptionId != verifiedProviderSubscriptionId) return@withTransaction Result.ReviewRequired
                    // Keep the current row's category, read state and user changes.
                    // Direction comes from the just-verified provider record.
                    dao.update(candidate.copy(systemSmsId = providerId, isOutgoing = providerType == 2,
                        subscriptionId = candidate.subscriptionId ?: verifiedProviderSubscriptionId))
                    return@withTransaction Result.Linked(candidate.id, false)
                }
            }
            val normalized = SenderNormalizer.normalize(message.sender)
            val threadId = ThreadIdentity.resolve(dao, message.sender, normalized, providerThreadId)
            val entity = message.toEntity(RestoreIssues()).copy(
                id = 0,
                threadId = threadId,
                normalizedSender = normalized,
                systemSmsId = providerId,
                providerThreadId = ThreadIdentity.anchorFor(message.sender, providerThreadId),
                isOutgoing = providerType == 2,
                // Source subscription ids are device-local. The caller may
                // only add SIM information after verifying the current provider.
                subscriptionId = verifiedProviderSubscriptionId,
            )
            val inserted = dao.insertIgnore(entity)
            if (inserted != -1L) return@withTransaction Result.Linked(inserted, true)
            // Never REPLACE on a unique-id collision; a concurrent import may
            // have won. Verify the actual current record before linking.
            val winner = dao.getBySystemId(providerId)
            if (winner != null && winner.matches(message) &&
                winner.deletedAt == null && winner.isOutgoing == (providerType == 2)
            ) Result.Linked(winner.id, false) else Result.ReviewRequired
        }
    }

    /**
     * Restores a PostBox-only message (such as a scheduled draft, MMS, or
     * legacy row with no verified Android SMS match) into Room only without
     * touching Android's SMS store.
     */
    internal suspend fun linkRoomOnly(message: MessageBackup): Result {
        val dao = database.messageDao()
        return database.withTransaction {
            val candidates = dao.restoreCandidates(message.sender, message.body, message.timestamp)
            if (candidates.any { it.deletedAt != null }) return@withTransaction Result.ReviewRequired
            val existing = candidates.firstOrNull()
            if (existing != null) return@withTransaction Result.Linked(existing.id, false)
            val normalized = SenderNormalizer.normalize(message.sender)
            val threadId = ThreadIdentity.resolve(dao, message.sender, normalized, null)
            val entity = message.toEntity(RestoreIssues()).copy(
                id = 0,
                threadId = threadId,
                normalizedSender = normalized,
                systemSmsId = null,
                providerThreadId = null,
                isOutgoing = message.appOutgoingHint ?: false,
                dateSent = message.sourceDateSent,
                subscriptionId = null,
            )
            val inserted = dao.insertIgnore(entity)
            if (inserted != -1L) Result.Linked(inserted, true) else Result.ReviewRequired
        }
    }

    private fun MessageEntity.matches(message: MessageBackup): Boolean =
        sender == message.sender && body == message.body && timestamp == message.timestamp
}
