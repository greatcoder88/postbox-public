package app.clearsms.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.workDataOf
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.clearsms.data.backup.DriveHttpTransport
import app.clearsms.data.backup.drive.DriveAuthorization
import app.clearsms.data.backup.drive.DriveBackupService
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Runs only after explicit opt-in; network constraints are managed by WorkManager. */
@HiltWorker
class DriveBackupWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted params: WorkerParameters,
    private val backup: DriveBackupService,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = DriveBackupNotifications.withProgressCleanup(context, id) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        if (!manual && !prefs.getBoolean(KEY_ENABLED, false)) return@withProgressCleanup Result.success()
        try {
            updateStage("connecting")
            withContext(Dispatchers.IO) {
            val email = prefs.getString("account_email", null)
            if (email.isNullOrBlank()) throw DriveAuthorization.NeedsConsentException()
            val token = DriveAuthorization.tokenForBackground(context, email)
            val expectedAccount = prefs.getString("account_id", null)
            if (expectedAccount.isNullOrBlank() || backup.account(token).id != expectedAccount) {
                prefs.edit().putString(KEY_LAST_ERROR, "sign_in").putBoolean("connected", false).apply()
                if (!manual) DriveBackupNotifications.showAttention(context)
                return@withContext Result.failure()
            }
            val numberFormat = java.text.NumberFormat.getIntegerInstance()
            var lastNotifPercent = -1
            var lastUploadPercent = -1
            var lastUploadedBytes = -1L
            val result = backup.upload(
                token,
                onStage = { stage -> updateStage(stage) },
                onProgress = { current, total ->
                    setProgress(
                        workDataOf(
                            KEY_STAGE to "preparing",
                            KEY_PROGRESS_CURRENT to current,
                            KEY_PROGRESS_TOTAL to total,
                        ),
                    )
                    if (total > 0) {
                        val pct = ((current.toLong() * 100L) / total.toLong()).toInt().coerceIn(0, 100)
                        if (pct != lastNotifPercent && (pct == 0 || pct == 100 || pct - lastNotifPercent >= 2)) {
                            lastNotifPercent = pct
                            val detail = context.getString(
                                app.clearsms.R.string.drive_progress_notif_detail,
                                context.getString(
                                    app.clearsms.R.string.drive_progress_messages_count,
                                    numberFormat.format(current),
                                    numberFormat.format(total),
                                ),
                                pct,
                            )
                            DriveBackupNotifications.updateProgress(context, id, "preparing", current, total, detail)
                        }
                    }
                },
                onUploadProgress = { uploaded, total ->
                    if (total > 0L && uploaded >= lastUploadedBytes) {
                        lastUploadedBytes = uploaded
                        val pct = ((uploaded * 100L) / total).toInt().coerceIn(0, 100)
                        if (pct != lastUploadPercent && (pct == 0 || pct == 100 || pct - lastUploadPercent >= 2)) {
                            lastUploadPercent = pct
                            val progressData = workDataOf(
                                KEY_STAGE to "uploading",
                                KEY_BYTES_CURRENT to uploaded,
                                KEY_BYTES_TOTAL to total,
                            )
                            try {
                                setProgressAsync(progressData).get()
                            } catch (_: java.util.concurrent.ExecutionException) {
                            } catch (e: InterruptedException) {
                                Thread.currentThread().interrupt()
                            }
                            val uploadComplete = uploaded >= total
                            val countText = context.getString(
                                if (uploadComplete) {
                                    app.clearsms.R.string.drive_progress_bytes_uploaded
                                } else {
                                    app.clearsms.R.string.drive_progress_bytes_count
                                },
                                android.text.format.Formatter.formatShortFileSize(context, uploaded),
                                android.text.format.Formatter.formatShortFileSize(context, total),
                            )
                            val detail = context.getString(
                                app.clearsms.R.string.drive_progress_notif_detail,
                                countText,
                                pct,
                            )
                            DriveBackupNotifications.updateProgress(
                                context,
                                id,
                                if (uploadComplete) "upload_waiting" else "uploading",
                                pct,
                                100,
                                detail,
                            )
                        }
                    }
                },
            )
            prefs.edit().putLong(KEY_LAST_SUCCESS, System.currentTimeMillis())
                .putString(KEY_LAST_KIND, if (manual) "manual" else "automatic")
                .putString(KEY_LAST_ERROR, if (result.cleanupFailures == 0) "" else "cleanup").apply()
            DriveBackupNotifications.clearAttention(context)
            Result.success()
            }
        } catch (e: DriveBackupService.RecoveryRequiredException) {
            prefs.edit().putString(KEY_LAST_ERROR, "restore_recovery").apply()
            if (!manual) DriveBackupNotifications.showAttention(context)
            Result.failure()
        } catch (e: DriveAuthorization.NeedsConsentException) {
            prefs.edit().putString(KEY_LAST_ERROR, "sign_in").putBoolean("connected", false).apply()
            if (!manual) DriveBackupNotifications.showAttention(context)
            Result.failure()
        } catch (e: DriveHttpTransport.DriveHttpException) {
            if (e.status == 401 || e.status == 403) {
                prefs.edit().putString(KEY_LAST_ERROR, "sign_in").putBoolean("connected", false).apply()
                if (!manual) DriveBackupNotifications.showAttention(context)
                Result.failure()
            } else {
                prefs.edit().putString(KEY_LAST_ERROR, "upload").apply()
                if (!manual) DriveBackupNotifications.showAttention(context)
                if (manual) Result.failure() else Result.retry()
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            prefs.edit().putString(KEY_LAST_ERROR, "upload").apply()
            if (!manual) DriveBackupNotifications.showAttention(context)
            if (manual) Result.failure() else Result.retry()
        }
    }

    private suspend fun updateStage(stage: String) {
        setProgress(workDataOf(KEY_STAGE to stage))
        // Android can refuse a background foreground-service start. Work remains
        // scheduled even when a notification cannot be shown.
        try {
            setForeground(DriveBackupNotifications.create(context, id, stage))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: IllegalStateException) {
        } catch (_: SecurityException) {
        }
        // Keep the displayed stage in sync even if a foreground update was rejected.
        DriveBackupNotifications.updateProgress(context, id, stage, 0, 0)
    }

    companion object {
        const val PREFS = "drive_backup"
        const val KEY_ENABLED = "enabled"
        const val KEY_LAST_SUCCESS = "last_success"
        const val KEY_LAST_KIND = "last_success_kind"
        const val KEY_LAST_ERROR = "last_error"
        const val WORK_NAME = "drive_backup_periodic"
        const val MANUAL_WORK_NAME = "drive_backup_manual"
        const val KEY_STAGE = "stage"
        const val KEY_PROGRESS_CURRENT = "progress_current"
        const val KEY_PROGRESS_TOTAL = "progress_total"
        const val KEY_BYTES_CURRENT = "bytes_current"
        const val KEY_BYTES_TOTAL = "bytes_total"
        private const val KEY_MANUAL = "manual"

        fun backupNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<DriveBackupWorker>()
                .setInputData(workDataOf(KEY_MANUAL to true))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(MANUAL_WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }

        fun setSchedule(context: Context, days: Long) {
            require(days == 0L || days == 1L || days == 7L)
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.edit().putBoolean(KEY_ENABLED, days != 0L).apply()
            val work = WorkManager.getInstance(context)
            if (days == 0L) {
                work.cancelUniqueWork(WORK_NAME)
            } else {
                val request = PeriodicWorkRequestBuilder<DriveBackupWorker>(days, TimeUnit.DAYS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build()
                work.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
            }
        }
    }
}

