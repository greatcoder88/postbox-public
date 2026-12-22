package app.clearsms.work

import android.app.Notification
import android.app.Application
import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import app.clearsms.R
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class DriveBackupNotificationsTest {
    @Test fun `automatic backup alert is generic and is removed after recovery`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        DriveBackupNotifications.clearAttention(context)
        DriveBackupNotifications.showAttention(context)
        val alert = manager.activeNotifications.single { it.notification.channelId == DriveBackupNotifications.ALERT_CHANNEL_ID }
        assertThat(alert.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            .isEqualTo(context.getString(R.string.drive_alert_message))
        assertThat(alert.notification.flags and Notification.FLAG_ONGOING_EVENT).isEqualTo(0)
        DriveBackupNotifications.clearAttention(context)
        assertThat(manager.activeNotifications.filter { it.notification.channelId == DriveBackupNotifications.ALERT_CHANNEL_ID }).isEmpty()
    }

    @Test fun `progress notification uses the current stage and no message details`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = UUID.randomUUID()
        val preparing = DriveBackupNotifications.create(context, id, "preparing")
        val uploading = DriveBackupNotifications.create(context, id, "uploading")
        assertThat(preparing.notificationId).isEqualTo(uploading.notificationId)
        assertThat(preparing.foregroundServiceType).isEqualTo(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertThat(preparing.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            .isEqualTo(context.getString(R.string.drive_notification_title))
        assertThat(preparing.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            .isEqualTo(context.getString(R.string.drive_stage_preparing))
        assertThat(uploading.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            .isEqualTo(context.getString(R.string.drive_stage_uploading))
        assertThat(uploading.notification.flags and Notification.FLAG_ONGOING_EVENT).isNotEqualTo(0)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertThat(manager.getNotificationChannel(DriveBackupNotifications.CHANNEL_ID).importance)
            .isEqualTo(NotificationManager.IMPORTANCE_LOW)
    }

    @Test fun `determinate progress notification displays max progress and detail text`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val id = UUID.randomUUID()
        val info = DriveBackupNotifications.create(
            context, id, "uploading", current = 42, total = 100, detail = "4.2 MB of 10.0 MB · 42%",
        )
        assertThat(info.notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX)).isEqualTo(100)
        assertThat(info.notification.extras.getInt(Notification.EXTRA_PROGRESS)).isEqualTo(42)
        assertThat(info.notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)).isFalse()
        assertThat(info.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            .isEqualTo("4.2 MB of 10.0 MB · 42%")
    }
}
