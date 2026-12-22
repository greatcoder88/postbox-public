package app.clearsms.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.clearsms.data.backup.drive.DriveBackupService
import app.clearsms.sms.DefaultSmsAppHelper
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A restore is staged privately before this worker is enqueued. */
@HiltWorker
class DriveRestoreWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted params: WorkerParameters,
    private val backup: DriveBackupService,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val safety = context.getSharedPreferences(DriveBackupService.RESTORE_SAFETY_PREFS, Context.MODE_PRIVATE)
        try {
            setProgress(workDataOf(KEY_STAGE to "restoring"))
            try {
                setForeground(DriveBackupNotifications.create(context, id, "restoring"))
            } catch (e: CancellationException) { throw e }
              catch (_: IllegalStateException) { }
              catch (_: SecurityException) { }
            return withContext(Dispatchers.IO) {
                if (safety.getString("completed_id", null) == id.toString()) {
                    // Completion was durably recorded on an earlier run. A process death
                    // may have happened before that run could remove its staged input.
                    backup.deletePendingRestore(id)
                    clearRecoveryWarning()
                    runCatching { DriveBackupNotifications.showRestoreResult(context, true) }
                    return@withContext Result.success(workDataOf(
                        KEY_MESSAGES to safety.getInt(KEY_MESSAGES, 0),
                        KEY_SETTINGS to safety.getInt(KEY_SETTINGS, 0),
                        KEY_SKIPPED to safety.getInt(KEY_SKIPPED, 0),
                        KEY_DEFAULTED to safety.getInt(KEY_DEFAULTED, 0),
                        KEY_PROVIDER_INSERTED to safety.getInt(KEY_PROVIDER_INSERTED, 0),
                        KEY_SMS_DEFERRED to safety.getInt(KEY_SMS_DEFERRED, 0),
                        KEY_UNKNOWN_DIRECTION to safety.getInt(KEY_UNKNOWN_DIRECTION, 0),
                        KEY_NEEDS_REVIEW to safety.getBoolean(KEY_NEEDS_REVIEW, false),
                        KEY_PROVIDER_ASSIGNED_SIM to safety.getInt(KEY_PROVIDER_ASSIGNED_SIM, 0),
                        KEY_DEFERRED_DUPLICATE to safety.getInt(KEY_DEFERRED_DUPLICATE, 0),
                        KEY_DEFERRED_DELETED to safety.getInt(KEY_DEFERRED_DELETED, 0),
                        KEY_DEFERRED_CONFLICT to safety.getInt(KEY_DEFERRED_CONFLICT, 0),
                        KEY_ROOM_ONLY to safety.getInt(KEY_ROOM_ONLY, 0),
                    ))
                }
                val preview = backup.readPendingRestore(id)
                val unfinished = safety.getBoolean(DriveBackupService.KEY_RESTORE_UNFINISHED, false)
                if (unfinished && safety.getString("unfinished_id", null) == id.toString()) {
                    // Do not reapply after an interruption: messages may have arrived meanwhile.
                    throw IOException("Interrupted restore requires review")
                }
                val requestedRecovery = inputData.getBoolean(KEY_PRESERVE_RECOVERY, false)
                if (unfinished && !requestedRecovery) throw IOException("Recover the interrupted restore before starting another")
                val preserve = unfinished || requestedRecovery
                val useSmsProvider = !preserve && DefaultSmsAppHelper.isDefaultSmsApp(context)
                val numberFormat = java.text.NumberFormat.getIntegerInstance()
                var lastNotifPercent = -1
                val outcome = backup.restore(preview, preserveRecovery = preserve, workId = id, restoreSmsProvider = useSmsProvider, onProgress = { progress ->
                    setProgress(workDataOf(
                        KEY_STAGE to "restoring",
                        KEY_PROGRESS_CURRENT to progress.processed,
                        KEY_PROGRESS_TOTAL to progress.total,
                        KEY_PROVIDER_INSERTED to progress.inserted,
                        KEY_SMS_DEFERRED to progress.deferred,
                    ))
                    if (progress.total > 0) {
                        val pct = ((progress.processed.toLong() * 100L) / progress.total.toLong()).toInt().coerceIn(0, 100)
                        if (pct != lastNotifPercent && (pct == 0 || pct == 100 || pct - lastNotifPercent >= 2)) {
                            lastNotifPercent = pct
                            val detail = context.getString(
                                app.clearsms.R.string.drive_progress_notif_detail,
                                context.getString(
                                    app.clearsms.R.string.drive_progress_messages_count,
                                    numberFormat.format(progress.processed),
                                    numberFormat.format(progress.total),
                                ),
                                pct,
                            )
                            DriveBackupNotifications.updateProgress(context, id, "restoring", progress.processed, progress.total, detail)
                        }
                    }
                }, afterImport = { finished ->
                    if (!safety.edit().putBoolean(DriveBackupService.KEY_RESTORE_UNFINISHED, false)
                        .remove("unfinished_id")
                        .putString("completed_id", id.toString())
                        .putLong(KEY_COMPLETED_AT, System.currentTimeMillis())
                        .putBoolean(KEY_COMPLETED_FROM_RECOVERY, requestedRecovery)
                        .putInt(KEY_MESSAGES, finished.messages.messages)
                        .putInt(KEY_SETTINGS, finished.settings.applied)
                        .putInt(KEY_SKIPPED, finished.messages.skippedRows + finished.settings.skipped)
                        .putInt(KEY_DEFAULTED, finished.messages.defaultedValues)
                        .putInt(KEY_PROVIDER_INSERTED, finished.messages.providerInserted)
                        .putInt(KEY_SMS_DEFERRED, finished.messages.smsDeferred)
                        .putInt(KEY_UNKNOWN_DIRECTION, finished.messages.unknownDirection)
                        .putBoolean(KEY_NEEDS_REVIEW, false)
                        .putInt(KEY_PROVIDER_ASSIGNED_SIM, finished.messages.providerAssignedSim)
                        .putInt(KEY_DEFERRED_DUPLICATE, finished.messages.deferredDuplicate)
                        .putInt(KEY_DEFERRED_DELETED, finished.messages.deferredDeleted)
                        .putInt(KEY_DEFERRED_CONFLICT, finished.messages.deferredConflict)
                        .putInt(KEY_ROOM_ONLY, finished.messages.roomOnly)
                        .remove(KEY_ERROR_REASON)
                        .commit()) {
                        // A failed commit can still change the in-memory preference values.
                        // Re-arm the guard before releasing the restore lock.
                        safety.edit().putBoolean(DriveBackupService.KEY_RESTORE_UNFINISHED, true)
                            .putString("unfinished_id", id.toString()).remove("completed_id").commit()
                        throw IOException("Could not record restore completion")
                    }
                }, beforeImport = {
                    if (!safety.edit().putBoolean(DriveBackupService.KEY_RESTORE_UNFINISHED, true).putString("unfinished_id", id.toString()).remove("completed_id").commit()) {
                        throw IOException("Could not record restore recovery state")
                    }
                })
                val skipped = outcome.messages.skippedRows + outcome.settings.skipped
                if (outcome.messages.needsReview) {
                    // Do not claim success or drop the recovery copy when the
                    // provider restore stopped early or left unfinished rows.
                    backup.deletePendingRestore(id)
                    runCatching { DriveBackupNotifications.showRestoreResult(context, false) }
                    return@withContext Result.failure(workDataOf(
                        KEY_RECOVERY_REQUIRED to true,
                        KEY_NEEDS_REVIEW to true,
                        KEY_MESSAGES to outcome.messages.messages,
                        KEY_SETTINGS to outcome.settings.applied,
                        KEY_SKIPPED to skipped,
                        KEY_DEFAULTED to outcome.messages.defaultedValues,
                        KEY_PROVIDER_INSERTED to outcome.messages.providerInserted,
                        KEY_SMS_DEFERRED to outcome.messages.smsDeferred,
                        KEY_UNKNOWN_DIRECTION to outcome.messages.unknownDirection,
                        KEY_PROVIDER_ASSIGNED_SIM to outcome.messages.providerAssignedSim,
                        KEY_DEFERRED_DUPLICATE to outcome.messages.deferredDuplicate,
                        KEY_DEFERRED_DELETED to outcome.messages.deferredDeleted,
                        KEY_DEFERRED_CONFLICT to outcome.messages.deferredConflict,
                        KEY_ROOM_ONLY to outcome.messages.roomOnly,
                    ))
                }
                // The completion marker is committed by afterImport before we get here.
                backup.deletePendingRestore(id)
                clearRecoveryWarning()
                runCatching { DriveBackupNotifications.showRestoreResult(context, true) }
                Result.success(workDataOf(
                    KEY_MESSAGES to outcome.messages.messages,
                    KEY_SETTINGS to outcome.settings.applied,
                    KEY_SKIPPED to skipped,
                    KEY_DEFAULTED to outcome.messages.defaultedValues,
                    KEY_PROVIDER_INSERTED to outcome.messages.providerInserted,
                    KEY_SMS_DEFERRED to outcome.messages.smsDeferred,
                    KEY_UNKNOWN_DIRECTION to outcome.messages.unknownDirection,
                    KEY_NEEDS_REVIEW to false,
                    KEY_PROVIDER_ASSIGNED_SIM to outcome.messages.providerAssignedSim,
                    KEY_DEFERRED_DUPLICATE to outcome.messages.deferredDuplicate,
                    KEY_DEFERRED_DELETED to outcome.messages.deferredDeleted,
                    KEY_DEFERRED_CONFLICT to outcome.messages.deferredConflict,
                    KEY_ROOM_ONLY to outcome.messages.roomOnly,
                ))
            }
        } catch (e: CancellationException) {
            // WorkManager can restart this worker. Keep staged input and the original recovery copy.
            safety.edit().putString(KEY_ERROR_REASON, sanitizeThrowable(e, prefix = "Cancelled")).commit()
            throw e
        } catch (e: Error) {
            val reason = sanitizeThrowable(e)
            safety.edit().putString(KEY_ERROR_REASON, reason).commit()
            throw e
        } catch (e: Exception) {
            val recoveryRequired = safety.getBoolean(DriveBackupService.KEY_RESTORE_UNFINISHED, false)
            val reason = sanitizeThrowable(e)
            safety.edit().putString(KEY_ERROR_REASON, reason).commit()
            // This worker returns terminal failure; the separate recovery copy is retained.
            backup.deletePendingRestore(id)
            runCatching { DriveBackupNotifications.showRestoreResult(context, false) }
            return Result.failure(workDataOf(
                KEY_RECOVERY_REQUIRED to recoveryRequired,
                KEY_ERROR_REASON to reason,
            ))
        }
    }

    private fun sanitizeThrowable(error: Throwable, prefix: String? = null): String {
        val name = prefix ?: error.javaClass.simpleName.ifBlank { "Error" }
        val detail = error.message?.replace(Regex("[\\r\\n]+"), " ")?.trim().orEmpty()
        return if (detail.isEmpty()) name else "$name: ${detail.take(160)}"
    }

    private fun clearRecoveryWarning() {
        val prefs = context.getSharedPreferences(DriveBackupWorker.PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(DriveBackupWorker.KEY_LAST_ERROR, "") == "restore_recovery") {
            prefs.edit().remove(DriveBackupWorker.KEY_LAST_ERROR).apply()
        }
    }

    companion object {
        const val WORK_NAME = "drive_restore_manual"
        const val KEY_PRESERVE_RECOVERY = "preserve_recovery"
        const val KEY_STAGE = "stage"
        const val KEY_PROGRESS_CURRENT = "progress_current"
        const val KEY_PROGRESS_TOTAL = "progress_total"
        const val KEY_MESSAGES = "messages"
        const val KEY_SETTINGS = "settings"
        const val KEY_SKIPPED = "skipped"
        const val KEY_DEFAULTED = "defaulted"
        const val KEY_PROVIDER_INSERTED = "provider_inserted"
        const val KEY_SMS_DEFERRED = "sms_deferred"
        const val KEY_UNKNOWN_DIRECTION = "unknown_direction"
        const val KEY_NEEDS_REVIEW = "needs_review"
        const val KEY_PROVIDER_ASSIGNED_SIM = "provider_assigned_sim"
        const val KEY_DEFERRED_DUPLICATE = "deferred_duplicate"
        const val KEY_DEFERRED_DELETED = "deferred_deleted"
        const val KEY_DEFERRED_CONFLICT = "deferred_conflict"
        const val KEY_ROOM_ONLY = "room_only"
        const val KEY_ERROR_REASON = "error_reason"
        const val KEY_RECOVERY_REQUIRED = "recovery_required"
        const val KEY_COMPLETED_AT = "completed_at"
        const val KEY_COMPLETED_FROM_RECOVERY = "completed_from_recovery"
    }
}

