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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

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

    @Test fun `determinate progress notification displays stage alongside count and percentage`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val id = UUID.randomUUID()
        val info = DriveBackupNotifications.create(
            context, id, "uploading", current = 42, total = 100, detail = "4.2 MB of 10.0 MB · 42%",
        )
        assertThat(info.notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX)).isEqualTo(100)
        assertThat(info.notification.extras.getInt(Notification.EXTRA_PROGRESS)).isEqualTo(42)
        assertThat(info.notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)).isFalse()
        assertThat(info.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            .isEqualTo("${context.getString(R.string.drive_progress_backup_uploading)} · 4.2 MB of 10.0 MB · 42%")
    }

    @Test fun `verifying stage notification is indeterminate and replaces upload progress in place`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val id = UUID.randomUUID()

        DriveBackupNotifications.updateProgress(context, id, "uploading", 0, 100, "0 B of 1.0 KB · 0%")
        DriveBackupNotifications.updateProgress(context, id, "upload_waiting", 100, 100, "1.0 KB of 1.0 KB uploaded · 100%")
        val uploadNotif = manager.activeNotifications.single {
            it.notification.channelId == DriveBackupNotifications.CHANNEL_ID
        }
        assertThat(uploadNotif.notification.extras.getInt(Notification.EXTRA_PROGRESS)).isEqualTo(100)
        assertThat(uploadNotif.notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)).isFalse()
        assertThat(uploadNotif.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            .isEqualTo("${context.getString(R.string.drive_stage_upload_waiting)} · 1.0 KB of 1.0 KB uploaded · 100%")

        val verifying = DriveBackupNotifications.create(context, id, "verifying")
        assertThat(verifying.notificationId).isEqualTo(uploadNotif.id)
        assertThat(verifying.notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)).isTrue()
        assertThat(verifying.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            .isEqualTo(context.getString(R.string.drive_stage_verifying))
    }

    @Test fun `preparing and restoring notifications keep stage text alongside count and percentage`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val id = UUID.randomUUID()
        val preparing = DriveBackupNotifications.create(
            context, id, "preparing", current = 5, total = 10, detail = "5 of 10 messages · 50%",
        )
        assertThat(preparing.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            .isEqualTo("${context.getString(R.string.drive_progress_backup_preparing)} · 5 of 10 messages · 50%")

        val restoring = DriveBackupNotifications.create(
            context, id, "restoring", current = 3, total = 4, detail = "3 of 4 messages · 75%",
        )
        assertThat(restoring.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            .isEqualTo("${context.getString(R.string.drive_stage_restoring_background)} · 3 of 4 messages · 75%")
    }
    @Test fun `backup progress is cleared on success failure and cancellation without touching other work`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val otherId = UUID.randomUUID()
        DriveBackupNotifications.updateProgress(context, otherId, "restoring", 1, 2, "other")

        for (outcome in listOf("success", "failure", "cancellation")) {
            val id = UUID.randomUUID()
            val foreground = DriveBackupNotifications.create(context, id, "upload_waiting")
            val failure = try {
                DriveBackupNotifications.withProgressCleanup(context, id) {
                    DriveBackupNotifications.updateProgress(context, id, "upload_waiting", 100, 100, "uploaded")
                    assertThat(manager.activeNotifications.any { it.id == foreground.notificationId }).isTrue()
                    when (outcome) {
                        "failure" -> throw IllegalStateException("test failure")
                        "cancellation" -> throw CancellationException("test cancellation")
                        else -> Unit
                    }
                }
                null
            } catch (e: Exception) {
                e
            }
            when (outcome) {
                "failure" -> assertThat(failure).isInstanceOf(IllegalStateException::class.java)
                "cancellation" -> assertThat(failure).isInstanceOf(CancellationException::class.java)
                else -> assertThat(failure).isNull()
            }
            assertThat(manager.activeNotifications.any { it.id == foreground.notificationId }).isFalse()
            val other = DriveBackupNotifications.create(context, otherId, "restoring")
            assertThat(manager.activeNotifications.any { it.id == other.notificationId }).isTrue()
        }
        val other = DriveBackupNotifications.create(context, otherId, "restoring")
        manager.cancel(other.notificationId)
    }

    @Test fun `verifying update replaces waiting notification`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val id = UUID.randomUUID()
        val notificationId = DriveBackupNotifications.create(context, id, "upload_waiting").notificationId
        DriveBackupNotifications.updateProgress(context, id, "upload_waiting", 100, 100, "uploaded")
        DriveBackupNotifications.updateProgress(context, id, "verifying", 0, 0)
        val notification = manager.activeNotifications.single { it.id == notificationId }.notification
        assertThat(notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            .isEqualTo(context.getString(R.string.drive_stage_verifying))
        assertThat(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)).isTrue()
        manager.cancel(notificationId)
    }

}
