package app.clearsms.data.backup

import android.content.ContentValues
import android.content.Context
import android.provider.Telephony
import android.telephony.SubscriptionManager
import app.clearsms.sms.DefaultSmsAppHelper
import java.io.IOException
import java.util.UUID

/**
 * One-at-a-time provider restore primitive.
 *
 * This is deliberately not connected to user-facing restore until Room
 * reconciliation, concurrent changes, recovery and reporting are integrated.
 * Never send SMS and never log message contents.
 */
internal class SmsProviderRestoreApplier(
    private val context: Context,
    private val journal: SmsRestoreJournal,
) {
    internal sealed interface Result {
        data class Existing(val providerId: Long, val type: Int) : Result
        data class Applied(val providerId: Long, val type: Int, val insertedNow: Boolean = false) : Result
        data class Linked(val providerId: Long, val type: Int) : Result
        data object ReviewRequired : Result
        data class Deferred(val reason: SmsRestorePlanner.Reason) : Result
    }

    /**
     * The caller supplies every backup row sharing this exact key, so equal
     * rows are not treated as independent unique messages. A pending entry
     * cannot be retried automatically after interruption.
     *
     * [prefetchedSnapshot] may supply a batched read for fast path checks
     * (such as already-existing or ambiguous rows). Before performing any
     * provider insert, this method always performs a fresh targeted query so
     * concurrent changes in the provider are never missed.
     */
    internal fun apply(
        work: UUID,
        row: SmsRestorePlanner.BackupRow,
        allBackupRows: List<SmsRestorePlanner.BackupRow>,
        isRead: Boolean,
        dateSent: Long?,
        prefetchedSnapshot: List<SmsRestorePlanner.ProviderRow>? = null,
    ): Result {
        require(allBackupRows.all { it.key == row.key } && allBackupRows.count { it.id == row.id && it == row } == 1) { "Invalid backup group" }
        if (!DefaultSmsAppHelper.isDefaultSmsApp(context)) throw IOException("PostBox is not the default SMS app")
        val previous = journal.entry(work, row.id)
        if (previous?.phase == SmsRestoreJournal.Phase.PENDING) return Result.ReviewRequired

        val initialSnapshot = prefetchedSnapshot ?: SmsProviderSnapshot(context).read(listOf(row.key))
        if (previous != null) {
            val freshSnapshot = if (prefetchedSnapshot != null) {
                SmsProviderSnapshot(context).read(listOf(row.key))
            } else {
                initialSnapshot
            }
            val match = freshSnapshot.singleOrNull {
                it.id == previous.providerId && it.key == row.key &&
                    row.type != null && it.type == row.type
            } ?: return Result.ReviewRequired
            return if (previous.phase == SmsRestoreJournal.Phase.LINKED) {
                Result.Linked(match.id, match.type)
            } else {
                Result.Applied(match.id, match.type, insertedNow = false)
            }
        }

        when (val decision = SmsRestorePlanner.plan(allBackupRows, initialSnapshot)[row.id]
            ?: throw IOException("SMS restore plan is incomplete")) {
            is SmsRestorePlanner.Decision.Matched -> return Result.Existing(decision.providerId, decision.type)
            is SmsRestorePlanner.Decision.Unresolved -> return Result.Deferred(decision.reason)
            is SmsRestorePlanner.Decision.Insert -> {
                // Re-read the exact key group immediately before inserting when
                // the initial decision came from a batched snapshot, so newly
                // arrived or modified provider rows are still caught.
                val liveDecision = if (prefetchedSnapshot != null) {
                    val fresh = SmsProviderSnapshot(context).read(listOf(row.key))
                    when (val rechecked = SmsRestorePlanner.plan(allBackupRows, fresh)[row.id]
                        ?: throw IOException("SMS restore plan is incomplete")) {
                        is SmsRestorePlanner.Decision.Matched -> return Result.Existing(rechecked.providerId, rechecked.type)
                        is SmsRestorePlanner.Decision.Unresolved -> return Result.Deferred(rechecked.reason)
                        is SmsRestorePlanner.Decision.Insert -> rechecked
                    }
                } else {
                    decision
                }
                // Provider reads and writes cannot be made atomic with Room or
                // other messaging clients. Caller must serialize this operation
                // with app import paths and surface recovery uncertainty.
                if (!DefaultSmsAppHelper.isDefaultSmsApp(context)) throw IOException("PostBox is not the default SMS app")
                if (!journal.begin(work, row.id)) return Result.ReviewRequired
                val uri = if (liveDecision.type == Telephony.Sms.MESSAGE_TYPE_INBOX) {
                    Telephony.Sms.Inbox.CONTENT_URI
                } else {
                    Telephony.Sms.Sent.CONTENT_URI
                }
                val values = ContentValues().apply {
                    put(Telephony.Sms.ADDRESS, row.key.address)
                    put(Telephony.Sms.BODY, row.key.body)
                    put(Telephony.Sms.DATE, row.key.date)
                    put(Telephony.Sms.READ, if (isRead) 1 else 0)
                    put(Telephony.Sms.SEEN, 1)
                    if (dateSent != null && dateSent > 0) {
                        put(Telephony.Sms.DATE_SENT, dateSent)
                    }
                    // AOSP can otherwise assign the phone's default SMS SIM.
                    // A source-device subscription id is not portable.
                    put(Telephony.Sms.SUBSCRIPTION_ID, SubscriptionManager.INVALID_SUBSCRIPTION_ID)
                }
                val inserted = try {
                    context.contentResolver.insert(uri, values)
                } catch (_: Exception) {
                    // An exception can arrive after provider commit. Keep PENDING.
                    return Result.ReviewRequired
                } ?: return Result.ReviewRequired
                val providerId = inserted.lastPathSegment?.toLongOrNull()
                if (inserted.authority != Telephony.Sms.CONTENT_URI.authority || providerId == null || providerId <= 0) {
                    return Result.ReviewRequired
                }
                // If this durable commit fails the journal remains PENDING.
                journal.markApplied(work, row.id, providerId)
                return Result.Applied(providerId, liveDecision.type, insertedNow = true)
            }
        }
    }

    /**
     * Inserts one verified row belonging to a proven empty-provider duplicate
     * group. Caller must verify [SmsDuplicateGroupPolicy.Decision.InsertNext]
     * against a fresh provider snapshot immediately before calling this.
     */
    internal fun insertJournaledDuplicate(
        work: UUID,
        row: SmsRestorePlanner.BackupRow,
        isRead: Boolean,
        dateSent: Long?,
    ): Result {
        val type = requireNotNull(row.type) { "Duplicate insert requires verified SMS type" }
        require(type in 1..2) { "Invalid SMS type for duplicate insert" }
        if (!DefaultSmsAppHelper.isDefaultSmsApp(context)) throw IOException("PostBox is not the default SMS app")
        if (!journal.begin(work, row.id)) return Result.ReviewRequired
        val uri = if (type == Telephony.Sms.MESSAGE_TYPE_INBOX) {
            Telephony.Sms.Inbox.CONTENT_URI
        } else {
            Telephony.Sms.Sent.CONTENT_URI
        }
        val values = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, row.key.address)
            put(Telephony.Sms.BODY, row.key.body)
            put(Telephony.Sms.DATE, row.key.date)
            put(Telephony.Sms.READ, if (isRead) 1 else 0)
            put(Telephony.Sms.SEEN, 1)
            if (dateSent != null && dateSent > 0) {
                put(Telephony.Sms.DATE_SENT, dateSent)
            }
            put(Telephony.Sms.SUBSCRIPTION_ID, SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        }
        val inserted = try {
            context.contentResolver.insert(uri, values)
        } catch (_: Exception) {
            return Result.ReviewRequired
        } ?: return Result.ReviewRequired
        val providerId = inserted.lastPathSegment?.toLongOrNull()
        if (inserted.authority != Telephony.Sms.CONTENT_URI.authority || providerId == null || providerId <= 0) {
            return Result.ReviewRequired
        }
        journal.markApplied(work, row.id, providerId)
        return Result.Applied(providerId, type, insertedNow = true)
    }
}
