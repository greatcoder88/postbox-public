package app.clearsms.ui.settings

import android.content.Context
import android.app.NotificationManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.clearsms.R
import app.clearsms.work.DriveBackupWorker
import app.clearsms.work.DriveBackupNotifications
import app.clearsms.work.DriveRestoreWorker
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Controlled worker used by [DriveBackupProgressInstrumentedTest] to hold a
 * WorkManager job open while DriveBackupActivity is closed and reopened.
 */
class ControlledProgressWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        startedLatch.get()?.countDown()
        while (true) {
            val pending = nextProgress.getAndSet(null)
            if (pending != null) {
                setProgress(pending)
                progressAppliedLatch.get()?.countDown()
            }
            if (finishLatch.get()?.count == 0L) break
            withContext(Dispatchers.IO) { Thread.sleep(25L) }
        }
        return Result.success()
    }

    companion object {
        val startedLatch = AtomicReference<CountDownLatch?>()
        val finishLatch = AtomicReference<CountDownLatch?>()
        val nextProgress = AtomicReference<Data?>()
        val progressAppliedLatch = AtomicReference<CountDownLatch?>()

        fun reset() {
            startedLatch.set(CountDownLatch(1))
            finishLatch.set(CountDownLatch(1))
            nextProgress.set(null)
            progressAppliedLatch.set(null)
        }

        fun publishProgress(data: Data) {
            val applied = CountDownLatch(1)
            progressAppliedLatch.set(applied)
            nextProgress.set(data)
            check(applied.await(10, TimeUnit.SECONDS)) { "Timed out waiting for worker progress update" }
        }

        fun release() {
            finishLatch.get()?.countDown()
        }
    }
}


/** Exercises Android/WorkManager notification cleanup without a real Google account. */
class NotificationLifecycleWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        DriveBackupNotifications.withProgressCleanup(applicationContext, id) {
            setForeground(DriveBackupNotifications.create(applicationContext, id, "upload_waiting"))
            DriveBackupNotifications.updateProgress(applicationContext, id, "upload_waiting", 100, 100, "uploaded")
            started.get()?.countDown()
            withContext(Dispatchers.IO) { check(proceed.get()?.await(15, TimeUnit.SECONDS) == true) }
            DriveBackupNotifications.updateProgress(applicationContext, id, "verifying", 0, 0)
            verifying.get()?.countDown()
            withContext(Dispatchers.IO) { check(finish.get()?.await(15, TimeUnit.SECONDS) == true) }
            if (inputData.getBoolean("fail", false)) Result.failure() else Result.success()
        }

    companion object {
        val started = AtomicReference<CountDownLatch?>()
        val proceed = AtomicReference<CountDownLatch?>()
        val verifying = AtomicReference<CountDownLatch?>()
        val finish = AtomicReference<CountDownLatch?>()
        fun reset() {
            started.set(CountDownLatch(1))
            proceed.set(CountDownLatch(1))
            verifying.set(CountDownLatch(1))
            finish.set(CountDownLatch(1))
        }
        fun release() { proceed.get()?.countDown(); finish.get()?.countDown() }
    }
}

@RunWith(AndroidJUnit4::class)
class DriveBackupProgressInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val workManager: WorkManager = WorkManager.getInstance(context)

    @After
    fun tearDown() {
        ControlledProgressWorker.release()
        NotificationLifecycleWorker.release()
        workManager.cancelUniqueWork(DriveBackupWorker.MANUAL_WORK_NAME).result.get(5, TimeUnit.SECONDS)
        workManager.cancelUniqueWork(DriveRestoreWorker.WORK_NAME).result.get(5, TimeUnit.SECONDS)
        context.getSharedPreferences(DriveBackupWorker.PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove("last_started_restore_id")
            .commit()
    }

    @Test
    fun backupProgressSurvivesLeavingAndReopeningScreenAcrossAllStages() {
        ControlledProgressWorker.reset()
        val request = OneTimeWorkRequestBuilder<ControlledProgressWorker>().build()
        workManager.enqueueUniqueWork(
            DriveBackupWorker.MANUAL_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        ).result.get(10, TimeUnit.SECONDS)
        assertThat(ControlledProgressWorker.startedLatch.get()!!.await(15, TimeUnit.SECONDS)).isTrue()

        // 1. Preparing stage while screen is open
        ControlledProgressWorker.publishProgress(
            workDataOf(
                DriveBackupWorker.KEY_STAGE to "preparing",
                DriveBackupWorker.KEY_PROGRESS_CURRENT to 25,
                DriveBackupWorker.KEY_PROGRESS_TOTAL to 100,
            ),
        )
        ActivityScenario.launch(DriveBackupActivity::class.java).use {
            waitForTextOnScreen(context.getString(R.string.drive_progress_backup_preparing))
            waitForTextOnScreen("25%")
        }

        // 2. Leave screen, advance to uploading 50%, reopen screen
        ControlledProgressWorker.publishProgress(
            workDataOf(
                DriveBackupWorker.KEY_STAGE to "uploading",
                DriveBackupWorker.KEY_BYTES_CURRENT to 512L * 1024L,
                DriveBackupWorker.KEY_BYTES_TOTAL to 1024L * 1024L,
            ),
        )
        ActivityScenario.launch(DriveBackupActivity::class.java).use {
            waitForTextOnScreen(context.getString(R.string.drive_progress_backup_uploading))
            waitForTextOnScreen("50%")

            // 3. Upload reaches 100% while waiting for Drive response
            ControlledProgressWorker.publishProgress(
                workDataOf(
                    DriveBackupWorker.KEY_STAGE to "uploading",
                    DriveBackupWorker.KEY_BYTES_CURRENT to 1024L * 1024L,
                    DriveBackupWorker.KEY_BYTES_TOTAL to 1024L * 1024L,
                ),
            )
            waitForTextOnScreen(context.getString(R.string.drive_stage_upload_waiting))
            waitForTextOnScreen("uploaded")
            waitForTextOnScreen("100%")
        }

        // 4. Leave screen again, advance to verifying, reopen screen
        ControlledProgressWorker.publishProgress(
            workDataOf(DriveBackupWorker.KEY_STAGE to "verifying"),
        )
        ActivityScenario.launch(DriveBackupActivity::class.java).use {
            waitForTextOnScreen(context.getString(R.string.drive_stage_verifying))
            val text = collectScreenText()
            assertThat(text).doesNotContain(context.getString(R.string.drive_progress_backup_uploading))
        }
    }

    @Test
    fun restoreProgressSurvivesLeavingAndReopeningScreen() {
        ControlledProgressWorker.reset()
        val request = OneTimeWorkRequestBuilder<ControlledProgressWorker>().build()
        context.getSharedPreferences(DriveBackupWorker.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("last_started_restore_id", request.id.toString())
            .commit()
        workManager.enqueueUniqueWork(
            DriveRestoreWorker.WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        ).result.get(10, TimeUnit.SECONDS)
        assertThat(ControlledProgressWorker.startedLatch.get()!!.await(15, TimeUnit.SECONDS)).isTrue()

        ControlledProgressWorker.publishProgress(
            workDataOf(
                DriveRestoreWorker.KEY_STAGE to "restoring",
                DriveRestoreWorker.KEY_PROGRESS_CURRENT to 40,
                DriveRestoreWorker.KEY_PROGRESS_TOTAL to 100,
                DriveRestoreWorker.KEY_PROVIDER_INSERTED to 30,
                DriveRestoreWorker.KEY_SMS_DEFERRED to 10,
            ),
        )
        ActivityScenario.launch(DriveBackupActivity::class.java).use {
            waitForTextOnScreen(context.getString(R.string.drive_ux_restore_running))
            clickNodeWithText(context.getString(R.string.drive_b_restore))
            waitForTextOnScreen(context.getString(R.string.drive_stage_restoring_background))
            waitForTextOnScreen("40%")
        }

        // Leave screen, advance restore progress, reopen screen
        ControlledProgressWorker.publishProgress(
            workDataOf(
                DriveRestoreWorker.KEY_STAGE to "restoring",
                DriveRestoreWorker.KEY_PROGRESS_CURRENT to 80,
                DriveRestoreWorker.KEY_PROGRESS_TOTAL to 100,
                DriveRestoreWorker.KEY_PROVIDER_INSERTED to 70,
                DriveRestoreWorker.KEY_SMS_DEFERRED to 10,
            ),
        )
        ActivityScenario.launch(DriveBackupActivity::class.java).use {
            waitForTextOnScreen(context.getString(R.string.drive_ux_restore_running))
            clickNodeWithText(context.getString(R.string.drive_b_restore))
            waitForTextOnScreen(context.getString(R.string.drive_stage_restoring_background))
            waitForTextOnScreen("80%")
        }
    }


    @Test
    fun backupNotificationChangesStageAndDisappearsOnSuccessAndFailure() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS").close()
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        for (fail in listOf(false, true)) {
            NotificationLifecycleWorker.reset()
            val request = OneTimeWorkRequestBuilder<NotificationLifecycleWorker>()
                .setInputData(workDataOf("fail" to fail)).build()
            val notifId = DriveBackupNotifications.create(context, request.id, "upload_waiting").notificationId
            workManager.enqueue(request).result.get(10, TimeUnit.SECONDS)
            assertThat(NotificationLifecycleWorker.started.get()!!.await(15, TimeUnit.SECONDS)).isTrue()
            val waiting = waitForNotification(manager, notifId, context.getString(R.string.drive_stage_upload_waiting))
            assertThat(waiting.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
                .contains(context.getString(R.string.drive_stage_upload_waiting))
            NotificationLifecycleWorker.proceed.get()!!.countDown()
            assertThat(NotificationLifecycleWorker.verifying.get()!!.await(15, TimeUnit.SECONDS)).isTrue()
            val verifying = waitForNotification(manager, notifId, context.getString(R.string.drive_stage_verifying))
            assertThat(verifying.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
                .isEqualTo(context.getString(R.string.drive_stage_verifying))
            NotificationLifecycleWorker.finish.get()!!.countDown()
            val deadline = SystemClock.uptimeMillis() + 15_000L
            var state: WorkInfo.State? = null
            while (SystemClock.uptimeMillis() < deadline) {
                state = workManager.getWorkInfoById(request.id).get(5, TimeUnit.SECONDS)?.state
                if (state?.isFinished == true && manager.activeNotifications.none { it.id == notifId }) break
                SystemClock.sleep(100L)
            }
            assertThat(state).isEqualTo(if (fail) WorkInfo.State.FAILED else WorkInfo.State.SUCCEEDED)
            assertThat(manager.activeNotifications.any { it.id == notifId }).isFalse()
        }
    }


    @Test
    fun scheduledBackupProgressDisappearsWhenPeriodicWorkFinishes() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS").close()
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        NotificationLifecycleWorker.reset()
        val request = PeriodicWorkRequestBuilder<NotificationLifecycleWorker>(15, TimeUnit.MINUTES).build()
        val notifId = DriveBackupNotifications.create(context, request.id, "upload_waiting").notificationId
        val name = "notification-periodic-lifecycle-test"
        try {
            workManager.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.REPLACE, request).result.get(10, TimeUnit.SECONDS)
            assertThat(NotificationLifecycleWorker.started.get()!!.await(30, TimeUnit.SECONDS)).isTrue()
            waitForNotification(manager, notifId, context.getString(R.string.drive_stage_upload_waiting))
            NotificationLifecycleWorker.proceed.get()!!.countDown()
            assertThat(NotificationLifecycleWorker.verifying.get()!!.await(15, TimeUnit.SECONDS)).isTrue()
            val verifying = waitForNotification(manager, notifId, context.getString(R.string.drive_stage_verifying))
            assertThat(verifying.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
                .isEqualTo(context.getString(R.string.drive_stage_verifying))
            NotificationLifecycleWorker.finish.get()!!.countDown()
            val deadline = SystemClock.uptimeMillis() + 15_000L
            var state: WorkInfo.State? = null
            while (SystemClock.uptimeMillis() < deadline) {
                state = workManager.getWorkInfoById(request.id).get(5, TimeUnit.SECONDS)?.state
                if (state == WorkInfo.State.ENQUEUED && manager.activeNotifications.none { it.id == notifId }) break
                SystemClock.sleep(100L)
            }
            assertThat(state).isEqualTo(WorkInfo.State.ENQUEUED)
            assertThat(manager.activeNotifications.any { it.id == notifId }).isFalse()
        } finally {
            NotificationLifecycleWorker.release()
            workManager.cancelUniqueWork(name).result.get(10, TimeUnit.SECONDS)
        }
    }


    private fun waitForNotification(manager: NotificationManager, id: Int, text: String): android.app.Notification {
        val deadline = SystemClock.uptimeMillis() + 10_000L
        while (SystemClock.uptimeMillis() < deadline) {
            val notification = manager.activeNotifications.firstOrNull { it.id == id }?.notification
            if (notification?.extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()?.contains(text) == true) {
                return notification
            }
            SystemClock.sleep(100L)
        }
        error("Expected notification stage not visible; enabled=${manager.areNotificationsEnabled()} ids=${manager.activeNotifications.map { it.id }}")
    }

    private fun clickNodeWithText(label: String, timeoutMs: Long = 10_000L) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow
            if (root != null) {
                val target = findNodeWithText(root, label)
                if (target != null && clickSelfOrParent(target)) return
            }
            SystemClock.sleep(150L)
        }
        error("Could not click node with text: $label")
    }

    private fun findNodeWithText(node: AccessibilityNodeInfo?, label: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
        for (i in 0 until node.childCount) {
            findNodeWithText(node.getChild(i), label)?.let { return it }
        }
        return null
    }

    private fun clickSelfOrParent(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            current = current.parent
        }
        return false
    }

    private fun waitForTextOnScreen(expected: String, timeoutMs: Long = 10_000L) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var lastSnapshot = ""
        while (SystemClock.uptimeMillis() < deadline) {
            lastSnapshot = collectScreenText()
            if (lastSnapshot.contains(expected)) return
            SystemClock.sleep(150L)
        }
        assertThat(lastSnapshot).contains(expected)
    }

    private fun collectScreenText(): String {
        val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow ?: return ""
        val parts = mutableListOf<String>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null) return
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let(parts::add)
            node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(parts::add)
            for (i in 0 until node.childCount) {
                walk(node.getChild(i))
            }
        }
        walk(root)
        return parts.joinToString("\n")
    }
}
