package app.clearsms.data.backup

import android.app.role.RoleManager
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.ProgressUpdater
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import app.clearsms.data.backup.drive.DriveBackupService
import app.clearsms.data.db.AccountEntity
import app.clearsms.data.db.ClearSmsDatabase
import app.clearsms.data.db.MessageEntity
import app.clearsms.data.db.ReminderEntity
import app.clearsms.data.db.RuleEntity
import app.clearsms.data.db.TransactionEntity
import app.clearsms.data.prefs.SettingsRepositoryImpl
import app.clearsms.data.rules.RuleImporter
import app.clearsms.domain.model.AccountType
import app.clearsms.domain.model.Category
import app.clearsms.domain.model.ReminderType
import app.clearsms.domain.model.ThemeMode
import app.clearsms.domain.model.TransactionType
import app.clearsms.work.DriveRestoreWorker
import com.google.common.truth.Truth.assertThat
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.ByteArrayOutputStream
import java.io.File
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class DriveSmsRestoreFlowTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var db: ClearSmsDatabase
    private lateinit var backupManager: BackupManager
    private lateinit var settings: SettingsBackupManager
    private lateinit var repo: SettingsRepositoryImpl
    private lateinit var service: DriveBackupService
    private val preferenceFile get() = File(context.cacheDir, "drive-sms-restore-test.preferences_pb")
    private val recoveryFile get() = File(context.filesDir, "pre-drive-restore.zip")

    @Before
    fun setUp() {
        context.deleteDatabase("sms-restore-journal.db")
        context.getSharedPreferences(DriveBackupService.RESTORE_SAFETY_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        preferenceFile.delete()
        recoveryFile.delete()
        RestoreApplierProvider.rows.clear()
        RestoreApplierProvider.commitThenThrow = false
        RestoreApplierProvider.overrideSubscription = false
        Robolectric.setupContentProvider(RestoreApplierProvider::class.java, "sms")
        shadowOf(context.getSystemService(RoleManager::class.java)).addHeldRole(RoleManager.ROLE_SMS)

        db = Room.inMemoryDatabaseBuilder(context, ClearSmsDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { preferenceFile }
        repo = SettingsRepositoryImpl(dataStore)
        val rules = object : UserRuleStore {
            override suspend fun userRules(): List<RuleEntity> = emptyList()
            override suspend fun upsertUserRules(rules: List<RuleEntity>) = Unit
        }
        settings = SettingsBackupManager(dataStore, json, appVersion = "test", userRules = rules, ruleImporter = RuleImporter(json))
        backupManager = BackupManager(db, json, context = context)
        service = DriveBackupService(context, backupManager, settings, repo)
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
        recoveryFile.delete()
        preferenceFile.delete()
        File(context.filesDir, "drive-restore-pending").deleteRecursively()
        context.deleteDatabase("sms-restore-journal.db")
        context.getSharedPreferences(DriveBackupService.RESTORE_SAFETY_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        val roleManager = context.getSystemService(RoleManager::class.java)
        if (roleManager.isRoleHeld(RoleManager.ROLE_SMS)) {
            shadowOf(roleManager).removeHeldRole(RoleManager.ROLE_SMS)
        }
    }

    private fun worker(id: UUID): DriveRestoreWorker {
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
            .setId(id)
            .setWorkerFactory(factory)
            .setProgressUpdater(progress)
            .setForegroundUpdater(foreground)
            .build()
    }

    private fun sampleDocumentBytes(): ByteArray {
        val doc = BackupDocument(
            formatVersion = BackupDocument.FORMAT_VERSION,
            createdAt = 10_000L,
            messages = listOf(
                MessageBackup(
                    id = 100L, threadId = 1L, sender = "BANK", normalizedSender = "BANK",
                    body = "Debited 500", timestamp = 1_000L, isRead = true, isArchived = false,
                    category = "PERSONAL", smsType = 1, sourceSubscriptionId = 99, sourceDateSent = 900L,
                ),
                MessageBackup(
                    id = 101L, threadId = 1L, sender = "FRIEND", normalizedSender = "FRIEND",
                    body = "On my way", timestamp = 2_000L, isRead = true, isArchived = false,
                    category = "PERSONAL", smsType = 2, sourceSubscriptionId = 88,
                ),
                MessageBackup(
                    id = 102L, threadId = 2L, sender = "LEGACY", normalizedSender = "LEGACY",
                    body = "Unknown dir", timestamp = 3_000L, isRead = true, isArchived = false,
                    category = "PERSONAL", smsType = null,
                ),
            ),
            accounts = listOf(
                AccountBackup(id = 7L, accountNumber = "1234", bankName = "HDFC", type = "SAVINGS", lastKnownBalance = 9_500.0, lastUpdated = 1_000L),
            ),
            transactions = listOf(
                TransactionBackup(
                    id = 50L, amount = 500.0, type = "DEBIT", accountNumber = "1234",
                    bankName = "HDFC", timestamp = 1_000L, category = "OTHER", rawSmsId = 100L,
                ),
            ),
            reminders = listOf(
                ReminderBackup(
                    id = 60L, type = "CREDIT_CARD", dueDate = 5_000L, totalDue = 2_000.0,
                    accountLast4 = "1234", bankName = "HDFC", rawSmsId = 100L, createdAt = 1_000L,
                ),
            ),
        )
        return json.encodeToString(BackupDocument.serializer(), doc).toByteArray()
    }

    @Test
    fun driveRestoreRestoresToProviderAndRoomPreservesExistingRemapsIdsAndIsIdempotent() = runBlocking {
        // Pre-existing newer message must survive Drive restore.
        RestoreApplierProvider.addExisting(1, "NEWER", "Arrived after backup", 9_000L, 1)
        val newerLocalId = db.messageDao().insert(
            MessageEntity(
                id = 0, threadId = 99, sender = "NEWER", normalizedSender = "NEWER",
                body = "Arrived after backup", timestamp = 9_000L, category = Category.PERSONAL, systemSmsId = 1L,
            ),
        )
        repo.setTheme(ThemeMode.DARK)
        val settingsBytes = ByteArrayOutputStream().also { settings.exportTo(it) }.toByteArray()
        repo.setTheme(ThemeMode.LIGHT)

        val preview = DriveBackupService.Preview(3, 10_000L, sampleDocumentBytes(), settingsBytes)
        val firstId = UUID.randomUUID()
        service.savePendingRestore(firstId, preview)

        val firstResult = worker(firstId).doWork()
        assertThat(firstResult).isInstanceOf(ListenableWorker.Result.Success::class.java)
        val data = (firstResult as ListenableWorker.Result.Success).outputData
        assertThat(data.getInt(DriveRestoreWorker.KEY_MESSAGES, -1)).isEqualTo(3)
        assertThat(data.getInt(DriveRestoreWorker.KEY_PROVIDER_INSERTED, -1)).isEqualTo(2)
        assertThat(data.getInt(DriveRestoreWorker.KEY_ROOM_ONLY, -1)).isEqualTo(1)
        assertThat(data.getInt(DriveRestoreWorker.KEY_SMS_DEFERRED, -1)).isEqualTo(0)
        assertThat(data.getBoolean(DriveRestoreWorker.KEY_NEEDS_REVIEW, true)).isFalse()

        // Provider contains existing newer SMS + 2 verified restored SMS (never the PostBox-only row).
        assertThat(RestoreApplierProvider.rows).hasSize(3)
        // Room contains the newer message + 2 linked SMS + 1 PostBox-only row with no guessed SIM.
        val allMessages = db.messageDao().getAll()
        assertThat(allMessages).hasSize(4)
        assertThat(allMessages.any { it.id == newerLocalId }).isTrue()
        val bankMsg = allMessages.single { it.sender == "BANK" }
        val friendMsg = allMessages.single { it.sender == "FRIEND" }
        val legacyMsg = allMessages.single { it.sender == "LEGACY" }
        assertThat(bankMsg.isOutgoing).isFalse()
        assertThat(bankMsg.subscriptionId).isNull()
        assertThat(friendMsg.isOutgoing).isTrue()
        assertThat(friendMsg.subscriptionId).isNull()
        assertThat(legacyMsg.systemSmsId).isNull()
        assertThat(legacyMsg.subscriptionId).isNull()

        // Transactions and reminders are remapped to the new Room message/account IDs.
        val account = db.accountDao().getAll().single()
        val tx = db.transactionDao().getAll().single()
        val reminder = db.reminderDao().getAll().single()
        assertThat(tx.rawSmsId).isEqualTo(bankMsg.id)
        assertThat(tx.accountId).isEqualTo(account.id)
        assertThat(reminder.rawSmsId).isEqualTo(bankMsg.id)
        assertThat(repo.theme.first()).isEqualTo(ThemeMode.DARK)

        // Repeat restore with a new worker ID must not duplicate SMS, transactions, or reminders.
        val secondId = UUID.randomUUID()
        service.savePendingRestore(secondId, preview)
        val secondResult = worker(secondId).doWork()
        assertThat(secondResult).isInstanceOf(ListenableWorker.Result.Success::class.java)
        val secondData = (secondResult as ListenableWorker.Result.Success).outputData
        assertThat(secondData.getInt(DriveRestoreWorker.KEY_PROVIDER_INSERTED, -1)).isEqualTo(0)
        assertThat(RestoreApplierProvider.rows).hasSize(3)
        assertThat(db.messageDao().getAll()).hasSize(4)
        assertThat(db.transactionDao().getAll()).hasSize(1)
        assertThat(db.reminderDao().getAll()).hasSize(1)
    }

    @Test
    fun providerSimOverrideCompletesWithUnknownSimAndReportsCount() = runBlocking {
        RestoreApplierProvider.overrideSubscription = true
        repo.setTheme(ThemeMode.DARK)
        val settingsBytes = ByteArrayOutputStream().also { settings.exportTo(it) }.toByteArray()
        repo.setTheme(ThemeMode.LIGHT)

        val preview = DriveBackupService.Preview(3, 10_000L, sampleDocumentBytes(), settingsBytes)
        val id = UUID.randomUUID()
        service.savePendingRestore(id, preview)

        val result = worker(id).doWork()
        assertThat(result).isInstanceOf(ListenableWorker.Result.Success::class.java)
        val data = (result as ListenableWorker.Result.Success).outputData
        assertThat(data.getBoolean(DriveRestoreWorker.KEY_NEEDS_REVIEW, true)).isFalse()
        assertThat(data.getInt(DriveRestoreWorker.KEY_MESSAGES, -1)).isEqualTo(3)
        assertThat(data.getInt(DriveRestoreWorker.KEY_PROVIDER_INSERTED, -1)).isEqualTo(2)
        assertThat(data.getInt(DriveRestoreWorker.KEY_ROOM_ONLY, -1)).isEqualTo(1)
        assertThat(data.getInt(DriveRestoreWorker.KEY_PROVIDER_ASSIGNED_SIM, -1)).isEqualTo(2)
        assertThat(data.getInt(DriveRestoreWorker.KEY_SMS_DEFERRED, -1)).isEqualTo(0)
        assertThat(db.messageDao().getAll().all { it.subscriptionId == null }).isTrue()
        assertThat(repo.theme.first()).isEqualTo(ThemeMode.DARK)
        val safety = context.getSharedPreferences(DriveBackupService.RESTORE_SAFETY_PREFS, Context.MODE_PRIVATE)
        assertThat(safety.getBoolean(DriveBackupService.KEY_RESTORE_UNFINISHED, true)).isFalse()
        assertThat(safety.getInt(DriveRestoreWorker.KEY_PROVIDER_ASSIGNED_SIM, -1)).isEqualTo(2)
    }
}
