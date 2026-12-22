package app.clearsms.data.backup

import android.content.Context
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.ForegroundUpdater
import androidx.work.ProgressUpdater
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.clearsms.data.backup.drive.DriveBackupService
import app.clearsms.data.db.ClearSmsDatabase
import app.clearsms.data.db.MessageEntity
import app.clearsms.data.db.RuleEntity
import app.clearsms.data.prefs.SettingsRepositoryImpl
import app.clearsms.data.rules.RuleImporter
import app.clearsms.domain.model.Category
import app.clearsms.domain.model.ThemeMode
import app.clearsms.work.DriveRestoreWorker
import com.google.common.truth.Truth.assertThat
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DriveRestoreIntegrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var db: ClearSmsDatabase
    private lateinit var messages: BackupManager
    private lateinit var settings: SettingsBackupManager
    private lateinit var repo: SettingsRepositoryImpl
    private lateinit var service: DriveBackupService
    private val preferenceFile get() = File(context.cacheDir, "drive-restore-test.preferences_pb")
    private val recoveryFile get() = File(context.filesDir, "pre-drive-restore.zip")

    @Before fun setup() {
        context.getSharedPreferences(DriveBackupService.RESTORE_SAFETY_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        preferenceFile.delete()
        recoveryFile.delete()
        db = Room.inMemoryDatabaseBuilder(context, ClearSmsDatabase::class.java).allowMainThreadQueries().build()
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { preferenceFile }
        repo = SettingsRepositoryImpl(dataStore)
        val rules = object : UserRuleStore {
            override suspend fun userRules(): List<RuleEntity> = emptyList()
            override suspend fun upsertUserRules(rules: List<RuleEntity>) = Unit
        }
        settings = SettingsBackupManager(dataStore, json, appVersion = "test", userRules = rules, ruleImporter = RuleImporter(json))
        messages = BackupManager(db, json)
        service = DriveBackupService(context, messages, settings, repo)
    }

    @After fun cleanup() {
        scope.cancel()
        db.close()
        recoveryFile.delete()
        preferenceFile.delete()
        File(context.filesDir, "drive-restore-pending").deleteRecursively()
        context.getSharedPreferences(DriveBackupService.RESTORE_SAFETY_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun message(id: Long) = MessageEntity(
        id = id, threadId = 1, sender = "TEST", normalizedSender = "TEST",
        body = "synthetic $id", timestamp = id, category = Category.PERSONAL,
    )

    @Test fun `pruning preserves active and unknown staged files and the recovery copy`() {
        val directory = File(context.filesDir, "drive-restore-pending").apply { mkdirs() }
        val finished = UUID.randomUUID()
        val active = UUID.randomUUID()
        val unknown = UUID.randomUUID()
        listOf(finished, active, unknown).forEach { File(directory, "$it.zip").writeText("staged") }
        recoveryFile.writeText("recovery")
        service.pruneFinishedPendingRestores { it == finished }
        assertThat(File(directory, "$finished.zip").exists()).isFalse()
        assertThat(File(directory, "$active.zip").exists()).isTrue()
        assertThat(File(directory, "$unknown.zip").exists()).isTrue()
        assertThat(recoveryFile.readText()).isEqualTo("recovery")
    }

    @Test fun `restore replaces local data and recovery restores the previous state`() = runBlocking<Unit> {
        db.messageDao().insert(message(1))
        repo.setTheme(ThemeMode.DARK)
        val savedMessages = ByteArrayOutputStream().also { messages.exportTo(it) }.toByteArray()
        val savedSettings = ByteArrayOutputStream().also { settings.exportTo(it) }.toByteArray()

        db.messageDao().deleteAll()
        db.messageDao().insert(message(2))
        repo.setTheme(ThemeMode.LIGHT)
        val result = service.restore(DriveBackupService.Preview(1, 1, savedMessages, savedSettings))

        assertThat(result.messages.messages).isEqualTo(1)
        assertThat(result.settings.applied).isAtLeast(1)
        assertThat(db.messageDao().getAll().map { it.id }).containsExactly(1L)
        assertThat(repo.theme.first()).isEqualTo(ThemeMode.DARK)
        assertThat(service.hasRecovery()).isTrue()

        service.restore(service.previewRecovery(), preserveRecovery = true)
        assertThat(db.messageDao().getAll().map { it.id }).containsExactly(2L)
        assertThat(repo.theme.first()).isEqualTo(ThemeMode.LIGHT)
    }

    @Test fun `invalid restore data leaves existing messages and settings unchanged`() = runBlocking<Unit> {
        db.messageDao().insert(message(7))
        repo.setTheme(ThemeMode.LIGHT)
        val invalid = DriveBackupService.Preview(0, 1, "invalid".toByteArray(), "invalid".toByteArray())
        var rejected = false
        try { service.restore(invalid) } catch (_: IllegalArgumentException) { rejected = true }
        assertThat(rejected).isTrue()
        assertThat(db.messageDao().getAll().map { it.id }).containsExactly(7L)
        assertThat(repo.theme.first()).isEqualTo(ThemeMode.LIGHT)
        assertThat(service.hasRecovery()).isFalse()
    }

    private fun worker(id: UUID, preserveRecovery: Boolean = false): DriveRestoreWorker {
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
                DriveRestoreWorker(appContext, workerParameters, service)
        }
        val progress = object : ProgressUpdater {
            override fun updateProgress(context: Context, id: UUID, data: Data): ListenableFuture<Void?> = Futures.immediateVoidFuture()
        }
        val foreground = object : ForegroundUpdater {
            override fun setForegroundAsync(context: Context, id: UUID, foregroundInfo: ForegroundInfo): ListenableFuture<Void?> = Futures.immediateVoidFuture()
        }
        return TestListenableWorkerBuilder.from(context, DriveRestoreWorker::class.java)
            .setId(id).setInputData(workDataOf(DriveRestoreWorker.KEY_PRESERVE_RECOVERY to preserveRecovery)).setWorkerFactory(factory).setProgressUpdater(progress).setForegroundUpdater(foreground).build()
    }

    @Test fun `interrupted restore is not replayed and original recovery is retained`() = runBlocking<Unit> {
        db.messageDao().insert(message(1))
        repo.setTheme(ThemeMode.DARK)
        val savedMessages = ByteArrayOutputStream().also { messages.exportTo(it) }.toByteArray()
        val savedSettings = ByteArrayOutputStream().also { settings.exportTo(it) }.toByteArray()
        val preview = DriveBackupService.Preview(1, 1, savedMessages, savedSettings)
        db.messageDao().deleteAll()
        db.messageDao().insert(message(2))
        repo.setTheme(ThemeMode.LIGHT)
        val id = UUID.randomUUID()
        service.savePendingRestore(id, preview)
        val safety = context.getSharedPreferences(DriveBackupService.RESTORE_SAFETY_PREFS, Context.MODE_PRIVATE)

        // Simulate interruption after database mutation, before the worker recorded completion.
        service.restore(preview) { safety.edit().putBoolean(DriveBackupService.KEY_RESTORE_UNFINISHED, true).putString("unfinished_id", id.toString()).commit() }
        assertThat(safety.getBoolean(DriveBackupService.KEY_RESTORE_UNFINISHED, false)).isTrue()
        db.messageDao().insert(message(3))
        val result = worker(id).doWork()
        assertThat(result).isInstanceOf(ListenableWorker.Result.Failure::class.java)
        assertThat(java.io.File(context.filesDir, "drive-restore-pending/$id.zip").exists()).isFalse()
        assertThat(service.hasRecovery()).isTrue()
        assertThat(safety.getBoolean(DriveBackupService.KEY_RESTORE_UNFINISHED, false)).isTrue()
        assertThat(db.messageDao().getAll().map { it.id }).containsExactly(1L, 3L)
        val nextDriveAttempt = UUID.randomUUID()
        service.savePendingRestore(nextDriveAttempt, preview)
        assertThat(worker(nextDriveAttempt).doWork()).isInstanceOf(ListenableWorker.Result.Failure::class.java)
        assertThat(db.messageDao().getAll().map { it.id }).containsExactly(1L, 3L)
        val recoveryAttempt = UUID.randomUUID()
        service.savePendingRestore(recoveryAttempt, service.previewRecovery())
        assertThat(worker(recoveryAttempt, preserveRecovery = true).doWork()).isInstanceOf(ListenableWorker.Result.Success::class.java)
        assertThat(safety.getLong(DriveRestoreWorker.KEY_COMPLETED_AT, 0L)).isGreaterThan(0L)
        assertThat(safety.getBoolean(DriveRestoreWorker.KEY_COMPLETED_FROM_RECOVERY, false)).isTrue()
        assertThat(db.messageDao().getAll().map { it.id }).containsExactly(2L)
        assertThat(repo.theme.first()).isEqualTo(ThemeMode.LIGHT)
    }

    @Test fun `completed worker is not replayed after an interrupted result delivery`() = runBlocking<Unit> {
        db.messageDao().insert(message(1))
        val savedMessages = ByteArrayOutputStream().also { messages.exportTo(it) }.toByteArray()
        val savedSettings = ByteArrayOutputStream().also { settings.exportTo(it) }.toByteArray()
        val preview = DriveBackupService.Preview(1, 1, savedMessages, savedSettings)
        db.messageDao().deleteAll()
        db.messageDao().insert(message(2))
        val id = UUID.randomUUID()
        service.savePendingRestore(id, preview)
        val safety = context.getSharedPreferences(DriveBackupService.RESTORE_SAFETY_PREFS, Context.MODE_PRIVATE)
        assertThat(worker(id).doWork()).isInstanceOf(ListenableWorker.Result.Success::class.java)
        assertThat(java.io.File(context.filesDir, "drive-restore-pending/$id.zip").exists()).isFalse()
        assertThat(safety.getBoolean(DriveBackupService.KEY_RESTORE_UNFINISHED, true)).isFalse()
        assertThat(safety.getLong(DriveRestoreWorker.KEY_COMPLETED_AT, 0L)).isGreaterThan(0L)
        assertThat(safety.getBoolean(DriveRestoreWorker.KEY_COMPLETED_FROM_RECOVERY, true)).isFalse()
        db.messageDao().insert(message(3))
        assertThat(worker(id).doWork()).isInstanceOf(ListenableWorker.Result.Success::class.java)
        assertThat(db.messageDao().getAll().map { it.id }).containsExactly(1L, 3L)
        service.restore(service.previewRecovery(), preserveRecovery = true)
        assertThat(db.messageDao().getAll().map { it.id }).containsExactly(2L)
    }

    @Test fun `restore guard blocks backup and callback failure leaves database intact`() = runBlocking<Unit> {
        db.messageDao().insert(message(7))
        val payload = ByteArrayOutputStream().also { messages.exportTo(it) }.toByteArray()
        val prefs = ByteArrayOutputStream().also { settings.exportTo(it) }.toByteArray()
        val safety = context.getSharedPreferences(DriveBackupService.RESTORE_SAFETY_PREFS, Context.MODE_PRIVATE)
        safety.edit().putBoolean(DriveBackupService.KEY_RESTORE_UNFINISHED, true).commit()
        var blocked = false
        try { service.upload("unused") } catch (_: DriveBackupService.RecoveryRequiredException) { blocked = true }
        assertThat(blocked).isTrue()
        safety.edit().clear().commit()
        var rejected = false
        try { service.restore(DriveBackupService.Preview(1, 1, payload, prefs)) { throw IOException("cannot persist safety state") } }
        catch (_: IOException) { rejected = true }
        assertThat(rejected).isTrue()
        assertThat(db.messageDao().getAll().map { it.id }).containsExactly(7L)
        assertThat(service.hasRecovery()).isTrue()
    }


    @Test fun `large archive restores 16013 synthetic messages and settings through worker`() = runBlocking<Unit> {
        val originals = (1L..16013L).map { id ->
            message(id).copy(
                sender = "Sender-${id % 27}",
                normalizedSender = "Sender-${id % 27}",
                body = if (id % 2L == 0L) "संदेश $id – नमस्ते" else "Synthetic message $id: line one\nline two",
                timestamp = 1_700_000_000_000L + id,
                isRead = id % 3L == 0L,
                isArchived = id % 7L == 0L,
            )
        }
        db.messageDao().insertAll(originals)
        repo.setTheme(ThemeMode.DARK)
        val msgBytes = ByteArrayOutputStream().also { messages.exportTo(it) }.toByteArray()
        val settingsBytes = ByteArrayOutputStream().also { settings.exportTo(it) }.toByteArray()
        val zip = ByteArrayOutputStream().also { DriveBackupArchive.write(it, msgBytes, settingsBytes) }.toByteArray()
        val archive = DriveBackupArchive.read(zip.inputStream())
        val count = messages.validateFrom(archive.messages.inputStream())
        assertThat(count).isEqualTo(16013)
        settings.validateFrom(archive.settings.inputStream())

        db.messageDao().deleteAll()
        db.messageDao().insert(message(20000))
        repo.setTheme(ThemeMode.LIGHT)
        val id = UUID.randomUUID()
        service.savePendingRestore(id, DriveBackupService.Preview(count, 1, archive.messages, archive.settings))
        assertThat(worker(id).doWork()).isInstanceOf(ListenableWorker.Result.Success::class.java)

        val actual = db.messageDao().getAll().sortedBy { it.id }
        assertThat(actual).hasSize(16013)
        for ((expected, restored) in originals.zip(actual)) {
            assertThat(restored.id).isEqualTo(expected.id)
            assertThat(restored.sender).isEqualTo(expected.sender)
            assertThat(restored.body).isEqualTo(expected.body)
            assertThat(restored.timestamp).isEqualTo(expected.timestamp)
            assertThat(restored.isRead).isEqualTo(expected.isRead)
            assertThat(restored.isArchived).isEqualTo(expected.isArchived)
            assertThat(restored.category).isEqualTo(expected.category)
        }
        assertThat(repo.theme.first()).isEqualTo(ThemeMode.DARK)
        assertThat(service.hasRecovery()).isTrue()
        service.restore(service.previewRecovery(), preserveRecovery = true)
        assertThat(db.messageDao().getAll().map { it.id }).containsExactly(20000L)
        assertThat(repo.theme.first()).isEqualTo(ThemeMode.LIGHT)
    }

    @Test fun `failed completion recording retains recovery guard`() = runBlocking<Unit> {
        db.messageDao().insert(message(4))
        val payload = ByteArrayOutputStream().also { messages.exportTo(it) }.toByteArray()
        val settingsData = ByteArrayOutputStream().also { settings.exportTo(it) }.toByteArray()
        val safety = context.getSharedPreferences(DriveBackupService.RESTORE_SAFETY_PREFS, Context.MODE_PRIVATE)
        var failed = false
        try {
            service.restore(DriveBackupService.Preview(1, 1, payload, settingsData),
                afterImport = { throw IOException("completion write failed") },
                beforeImport = { safety.edit().putBoolean(DriveBackupService.KEY_RESTORE_UNFINISHED, true).commit() })
        } catch (_: IOException) { failed = true }
        assertThat(failed).isTrue()
        assertThat(safety.getBoolean(DriveBackupService.KEY_RESTORE_UNFINISHED, false)).isTrue()
        assertThat(service.hasRecovery()).isTrue()
        var blocked = false
        try { service.upload("unused") } catch (_: DriveBackupService.RecoveryRequiredException) { blocked = true }
        assertThat(blocked).isTrue()
    }
}

