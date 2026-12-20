package app.clearsms.work

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class DriveBackupSchedulingTest {
    private lateinit var context: Context

    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    @After fun cleanup() {
        WorkManager.getInstance(context).cancelAllWork().result.get()
    }

    @Test fun `repeated manual requests keep one pending backup`() {
        DriveBackupWorker.backupNow(context)
        shadowOf(Looper.getMainLooper()).idle()
        val workManager = WorkManager.getInstance(context)
        val first = workManager.getWorkInfosForUniqueWork(DriveBackupWorker.MANUAL_WORK_NAME).get()
        assertThat(first).hasSize(1)
        assertThat(first.single().state.isFinished).isFalse()

        DriveBackupWorker.backupNow(context)
        shadowOf(Looper.getMainLooper()).idle()
        val second = workManager.getWorkInfosForUniqueWork(DriveBackupWorker.MANUAL_WORK_NAME).get()
        assertThat(second).hasSize(1)
        assertThat(second.single().id).isEqualTo(first.single().id)
    }

    @Test fun `daily and weekly schedules use the requested interval and off cancels work`() {
        val workManager = WorkManager.getInstance(context)
        val prefs = context.getSharedPreferences(DriveBackupWorker.PREFS, Context.MODE_PRIVATE)
        DriveBackupWorker.setSchedule(context, 1)
        shadowOf(Looper.getMainLooper()).idle()
        val daily = workManager.getWorkInfosForUniqueWork(DriveBackupWorker.WORK_NAME).get().single()
        assertThat(daily.periodicityInfo!!.repeatIntervalMillis).isEqualTo(TimeUnit.DAYS.toMillis(1))
        assertThat(prefs.getBoolean(DriveBackupWorker.KEY_ENABLED, false)).isTrue()

        DriveBackupWorker.setSchedule(context, 7)
        shadowOf(Looper.getMainLooper()).idle()
        val weekly = workManager.getWorkInfosForUniqueWork(DriveBackupWorker.WORK_NAME).get().single()
        assertThat(weekly.periodicityInfo!!.repeatIntervalMillis).isEqualTo(TimeUnit.DAYS.toMillis(7))

        DriveBackupWorker.setSchedule(context, 0)
        shadowOf(Looper.getMainLooper()).idle()
        val stopped = workManager.getWorkInfosForUniqueWork(DriveBackupWorker.WORK_NAME).get().single()
        assertThat(stopped.state.isFinished).isTrue()
        assertThat(prefs.getBoolean(DriveBackupWorker.KEY_ENABLED, true)).isFalse()
    }
}
