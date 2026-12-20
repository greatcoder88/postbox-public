package app.clearsms.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.ForegroundInfo
import app.clearsms.R
import app.clearsms.ui.settings.DriveBackupActivity

internal object DriveBackupNotifications {
    const val CHANNEL_ID = "drive_backup_progress"
    const val ALERT_CHANNEL_ID = "drive_backup_alerts"
    private const val ALERT_ID = 0x24000000
    private const val RESTORE_RESULT_ID = 0x25000000

    fun showRestoreResult(context: Context, success: Boolean) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(NotificationChannel(ALERT_CHANNEL_ID, context.getString(R.string.drive_alert_channel), NotificationManager.IMPORTANCE_DEFAULT))
        }
        val intent = Intent(context, DriveBackupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(context, 2, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(if (success) R.string.drive_restore_notification_success else R.string.drive_restore_notification_failure))
            .setContentText(context.getString(R.string.drive_restore_notification_open))
            .setContentIntent(pending).setAutoCancel(true).build()
        try { manager.notify(RESTORE_RESULT_ID, notification) } catch (_: SecurityException) { }
    }

    fun clearAttention(context: Context) {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(ALERT_ID)
    }

    fun showAttention(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(ALERT_CHANNEL_ID, context.getString(R.string.drive_alert_channel), NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val intent = Intent(context, DriveBackupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(context, 1, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.drive_alert_title))
            .setContentText(context.getString(R.string.drive_alert_message))
            .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(R.string.drive_alert_message)))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        try { manager.notify(ALERT_ID, notification) } catch (_: SecurityException) { }
    }

    fun create(context: Context, id: java.util.UUID, stage: String): ForegroundInfo {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.drive_notification_channel), NotificationManager.IMPORTANCE_LOW),
            )
        }
        val label = when (stage) {
            "connecting" -> R.string.drive_stage_connecting
            "preparing" -> R.string.drive_stage_preparing
            "restoring" -> R.string.drive_stage_restoring_background
            else -> R.string.drive_stage_uploading
        }
        val intent = Intent(context, DriveBackupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(if (stage == "restoring") R.string.drive_restore_notification_title else R.string.drive_notification_title))
            .setContentText(context.getString(label))
            .setContentIntent(pending)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(0, 0, true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
        val notificationId = 0x23000000 or (id.hashCode() and 0x00ffffff)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

}
