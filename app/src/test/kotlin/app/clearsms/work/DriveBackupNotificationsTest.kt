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
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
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

}
