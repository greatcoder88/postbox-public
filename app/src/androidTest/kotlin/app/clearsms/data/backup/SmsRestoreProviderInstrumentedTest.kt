package app.clearsms.data.backup

import android.content.Context
import android.provider.Telephony
import android.telephony.SubscriptionManager
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.clearsms.data.backup.drive.DriveBackupService
import app.clearsms.data.db.ClearSmsDatabase
import app.clearsms.data.db.MessageEntity
import app.clearsms.data.db.RuleEntity
import app.clearsms.data.prefs.SettingsRepositoryImpl
import app.clearsms.data.repository.ImportedSmsRow
import app.clearsms.data.repository.MessageRepositoryImpl
import app.clearsms.data.rules.BundledRuleLoader
import app.clearsms.data.rules.RuleEngine
import app.clearsms.data.rules.RuleImporter
import app.clearsms.domain.categorizer.ContactLookup
import app.clearsms.domain.categorizer.MessageCategorizer
import app.clearsms.domain.categorizer.SenderIdLookup
import app.clearsms.domain.model.Category
import app.clearsms.domain.model.ThemeMode
import app.clearsms.sms.DefaultSmsAppHelper
import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented verification against the real Android `Telephony.Sms` provider.
 * Uses synthetic test data only and deletes its own rows in [tearDown].
 */
@RunWith(AndroidJUnit4::class)
class SmsRestoreProviderInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: ClearSmsDatabase
    private lateinit var journal: SmsRestoreJournal
    private val work = UUID.fromString("9d561c4e-6935-443d-b472-5e32a17f2685")
    private val tag = "SmsRestoreProviderTest"

    @Before
    fun setUp() {
        assertThat(DefaultSmsAppHelper.isDefaultSmsApp(context)).isTrue()
        context.deleteDatabase("sms-restore-journal.db")
        db = Room.inMemoryDatabaseBuilder(context, ClearSmsDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        journal = SmsRestoreJournal(context)
        cleanupSyntheticRows()
    }

    @After
    fun tearDown() {
        cleanupSyntheticRows()
        db.close()
        journal.close()
        context.deleteDatabase("sms-restore-journal.db")
    }

    private fun cleanupSyntheticRows() {
        context.contentResolver.delete(
            Telephony.Sms.CONTENT_URI,
            "${Telephony.Sms.ADDRESS} IN (?, ?)",
            arrayOf(TEST_ADDRESS, TEST_ADDRESS_UNBLOCKED),
        )
    }

    private fun queryTestRows(address: String = TEST_ADDRESS): List<Pair<Int, Int?>> {
        val out = mutableListOf<Pair<Int, Int?>>()
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms.TYPE, Telephony.Sms.SUBSCRIPTION_ID),
            "${Telephony.Sms.ADDRESS} = ?",
            arrayOf(address),
            "${Telephony.Sms.DATE} ASC",
        )?.use { cursor ->
            val typeIdx = cursor.getColumnIndexOrThrow(Telephony.Sms.TYPE)
            val subIdx = cursor.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)
            while (cursor.moveToNext()) {
                val type = cursor.getInt(typeIdx)
                val sub = if (subIdx >= 0 && !cursor.isNull(subIdx)) cursor.getInt(subIdx) else null
                out += type to sub
            }
        }
        return out
    }

    private fun syntheticBackup(id: Long, date: Long, type: Int?, body: String) = MessageBackup(
        id = id,
        threadId = 10,
        sender = TEST_ADDRESS,
        normalizedSender = TEST_ADDRESS,
        body = body,
        timestamp = date,
        isRead = true,
        isArchived = false,
        category = "PERSONAL",
        smsType = type,
        sourceSubscriptionId = 999,
        sourceDateSent = if (type == Telephony.Sms.MESSAGE_TYPE_INBOX) date - 1000L else null,
    )

    @Test
    fun realProviderBehaviorForInvalidSubscriptionAndDirections() = runBlocking {
        val now = System.currentTimeMillis() - 60_000L
        val messages = listOf(
            syntheticBackup(1, now, Telephony.Sms.MESSAGE_TYPE_INBOX, "synthetic-in-1"),
            syntheticBackup(2, now + 5_000L, Telephony.Sms.MESSAGE_TYPE_SENT, "synthetic-out-1"),
            syntheticBackup(3, now + 10_000L, null, "synthetic-unknown-1"),
        )
        val session = SmsRestoreSession(context, db, journal)
        val outcome = session.apply(work, messages)

        val providerRows = queryTestRows()
        Log.i(
            tag,
            "outcome: linked=${outcome.linked} inserted=${outcome.inserted} deferred=${outcome.deferred} " +
                "unknownDir=${outcome.unknownDirection} needsReview=${outcome.needsReview} " +
                "providerRows=$providerRows",
        )

        // PostBox-only row (null smsType) must stay out of Android's SMS store
        // and restore cleanly into Room only.
        assertThat(outcome.roomOnly).isEqualTo(1)
        assertThat(outcome.deferred).isEqualTo(0)

        // Continue even if a provider assigns a SIM; count every unverified
        // assignment and never copy it into Room during this restore.
        assertThat(outcome.needsReview).isFalse()
        assertThat(outcome.linked).isEqualTo(3)
        assertThat(outcome.inserted).isEqualTo(2)
        assertThat(providerRows).hasSize(2)
        assertThat(outcome.providerAssignedSim)
            .isEqualTo(providerRows.count { it.second != null && it.second!! >= 0 })
        assertThat(providerRows.map { it.first }).containsExactly(
            Telephony.Sms.MESSAGE_TYPE_INBOX,
            Telephony.Sms.MESSAGE_TYPE_SENT,
        ).inOrder()
        assertThat(db.messageDao().getById(outcome.localIds.getValue(1L))!!.isOutgoing).isFalse()
        assertThat(db.messageDao().getById(outcome.localIds.getValue(2L))!!.isOutgoing).isTrue()
        assertThat(db.messageDao().getById(outcome.localIds.getValue(3L))!!.systemSmsId).isNull()
        assertThat(db.messageDao().getById(outcome.localIds.getValue(1L))!!.subscriptionId).isNull()
        assertThat(db.messageDao().getById(outcome.localIds.getValue(2L))!!.subscriptionId).isNull()

        // Repeat restore must not duplicate provider or Room rows.
        val retry = session.apply(work, messages)
        assertThat(retry.needsReview).isFalse()
        assertThat(retry.inserted).isEqualTo(0)
        assertThat(retry.linked).isEqualTo(3)
        assertThat(retry.roomOnly).isEqualTo(1)
        assertThat(queryTestRows()).hasSize(2)
        assertThat(db.messageDao().getAll()).hasSize(3)
    }

    @Test
    fun deletedLocalMessageIsNotInsertedIntoRealProvider() = runBlocking {
        val ts = System.currentTimeMillis() - 120_000L
        db.messageDao().insert(
            MessageEntity(
                id = 0,
                threadId = 1,
                sender = TEST_ADDRESS,
                normalizedSender = TEST_ADDRESS,
                body = "synthetic-deleted",
                timestamp = ts,
                category = Category.PERSONAL,
                deletedAt = ts + 1000L,
            ),
        )
        val outcome = SmsRestoreSession(context, db, journal).apply(
            work,
            listOf(syntheticBackup(10, ts, Telephony.Sms.MESSAGE_TYPE_INBOX, "synthetic-deleted")),
        )
        assertThat(outcome.needsReview).isFalse()
        assertThat(outcome.deferred).isEqualTo(1)
        assertThat(outcome.deferredBackupIds).containsExactly(10L)
        assertThat(queryTestRows()).isEmpty()
    }

    @Test
    fun duplicateBackupRowsRestoreOnEmptyStoreAndSkipOnSubsequentWork() = runBlocking {
        val ts = System.currentTimeMillis() - 180_000L
        val dupMessages = listOf(
            syntheticBackup(20, ts, Telephony.Sms.MESSAGE_TYPE_INBOX, "synthetic-dup"),
            syntheticBackup(21, ts, Telephony.Sms.MESSAGE_TYPE_INBOX, "synthetic-dup"),
        )
        val session = SmsRestoreSession(context, db, journal)
        val first = session.apply(work, dupMessages)
        assertThat(first.needsReview).isFalse()
        assertThat(first.linked).isEqualTo(2)
        assertThat(first.inserted).isEqualTo(2)
        assertThat(first.deferred).isEqualTo(0)
        assertThat(queryTestRows()).hasSize(2)
        assertThat(db.messageDao().getAll()).hasSize(2)

        // Repeat with the same work id does not duplicate provider or Room rows.
        val retry = session.apply(work, dupMessages)
        assertThat(retry.needsReview).isFalse()
        assertThat(retry.linked).isEqualTo(2)
        assertThat(retry.inserted).isEqualTo(0)
        assertThat(queryTestRows()).hasSize(2)
        assertThat(db.messageDao().getAll()).hasSize(2)

        // A new work item seeing existing rows skips duplicates instead of adding copies.
        val other = session.apply(UUID.randomUUID(), dupMessages)
        assertThat(other.needsReview).isFalse()
        assertThat(other.deferred).isEqualTo(2)
        assertThat(other.deferredDuplicate).isEqualTo(2)
        assertThat(queryTestRows()).hasSize(2)
        assertThat(db.messageDao().getAll()).hasSize(2)
    }

    @Test
    fun backupManagerEndToEndRestoresToRealProviderAndRemapsRelationships() = runBlocking {
        val ts = System.currentTimeMillis() - 240_000L
        val json = Json { ignoreUnknownKeys = true }
        val backupManager = BackupManager(db, json, context = context)

        // Existing newer message already in Room must survive non-destructive restore.
        val existingId = db.messageDao().insert(
            MessageEntity(
                id = 0,
                threadId = 50,
                sender = TEST_ADDRESS,
                normalizedSender = TEST_ADDRESS,
                body = "synthetic-existing-newer",
                timestamp = ts + 30_000L,
                category = Category.PERSONAL,
            ),
        )

        val doc = BackupDocument(
            formatVersion = BackupDocument.FORMAT_VERSION,
            createdAt = ts + 10_000L,
            messages = listOf(
                syntheticBackup(100L, ts, Telephony.Sms.MESSAGE_TYPE_INBOX, "synthetic-e2e-in"),
                syntheticBackup(101L, ts + 5_000L, Telephony.Sms.MESSAGE_TYPE_SENT, "synthetic-e2e-out"),
                syntheticBackup(102L, ts + 10_000L, null, "synthetic-e2e-unknown"),
            ),
            accounts = listOf(
                AccountBackup(id = 7L, accountNumber = "4321", bankName = "TESTBANK", type = "SAVINGS", lastKnownBalance = 1234.0, lastUpdated = ts),
            ),
            transactions = listOf(
                TransactionBackup(
                    id = 80L, amount = 250.0, type = "DEBIT", accountNumber = "4321",
                    bankName = "TESTBANK", timestamp = ts, category = "OTHER", rawSmsId = 100L,
                ),
            ),
            reminders = listOf(
                ReminderBackup(
                    id = 90L, type = "CREDIT_CARD", dueDate = ts + 60_000L, totalDue = 500.0,
                    accountLast4 = "4321", bankName = "TESTBANK", rawSmsId = 100L, createdAt = ts,
                ),
            ),
        )
        val payload = json.encodeToString(BackupDocument.serializer(), doc).toByteArray()

        val first = backupManager.importFromWithSmsProvider(payload.inputStream(), UUID.randomUUID())
        Log.i(
            tag,
            "e2e: linked=${first.messages} inserted=${first.providerInserted} deferred=${first.smsDeferred} " +
                "unknownDir=${first.unknownDirection} needsReview=${first.needsReview} " +
                "tx=${first.transactions} rem=${first.reminders}",
        )
        assertThat(first.needsReview).isFalse()
        assertThat(first.messages).isEqualTo(3)
        assertThat(first.providerInserted).isEqualTo(2)
        assertThat(first.roomOnly).isEqualTo(1)
        assertThat(first.smsDeferred).isEqualTo(0)
        assertThat(first.transactions).isEqualTo(1)
        assertThat(first.reminders).isEqualTo(1)

        val rows = queryTestRows()
        assertThat(rows).hasSize(2)
        assertThat(rows.map { it.first }).containsExactly(
            Telephony.Sms.MESSAGE_TYPE_INBOX,
            Telephony.Sms.MESSAGE_TYPE_SENT,
        ).inOrder()
        assertThat(rows.all { it.second == null || it.second == SubscriptionManager.INVALID_SUBSCRIPTION_ID }).isTrue()

        val allRoom = db.messageDao().getAll()
        assertThat(allRoom.any { it.id == existingId }).isTrue()
        assertThat(allRoom.single { it.body == "synthetic-e2e-unknown" }.systemSmsId).isNull()
        val restoredIn = allRoom.single { it.body == "synthetic-e2e-in" }
        val account = db.accountDao().getAll().single()
        assertThat(db.transactionDao().getAll().single().rawSmsId).isEqualTo(restoredIn.id)
        assertThat(db.transactionDao().getAll().single().accountId).isEqualTo(account.id)
        assertThat(db.reminderDao().getAll().single().rawSmsId).isEqualTo(restoredIn.id)

        // Repeat restore produces zero duplicates across provider and Room tables.
        val second = backupManager.importFromWithSmsProvider(payload.inputStream(), UUID.randomUUID())
        assertThat(second.needsReview).isFalse()
        assertThat(second.providerInserted).isEqualTo(0)
        assertThat(second.transactions).isEqualTo(0)
        assertThat(second.reminders).isEqualTo(0)
        assertThat(queryTestRows()).hasSize(2)
        assertThat(db.messageDao().getAll()).hasSize(4)
        assertThat(db.transactionDao().getAll()).hasSize(1)
        assertThat(db.reminderDao().getAll()).hasSize(1)
    }

    @Test
    fun pendingJournalEntrySurvivesReopenAndNeverDoubleInsertsOnRealProvider() = runBlocking {
        val ts = System.currentTimeMillis() - 300_000L
        val pendingWork = UUID.randomUUID()
        // Simulate process death right after journal.begin() wrote PENDING to disk.
        journal.begin(pendingWork, 500L)
        journal.close()
        journal = SmsRestoreJournal(context)

        val outcome = SmsRestoreSession(context, db, journal).apply(
            pendingWork,
            listOf(syntheticBackup(500L, ts, Telephony.Sms.MESSAGE_TYPE_INBOX, "synthetic-after-crash")),
        )
        assertThat(outcome.needsReview).isTrue()
        assertThat(outcome.unfinishedJournalRows).containsExactly(
            SmsRestoreJournal.Record(500L, SmsRestoreJournal.Phase.PENDING, null),
        )
        assertThat(queryTestRows()).isEmpty()
        assertThat(db.messageDao().getAll()).isEmpty()
    }

    @Test
    fun driveBackupServiceEndToEndOnRealProviderPreservesExistingAndSettings() = runBlocking {
        val ts = System.currentTimeMillis() - 360_000L
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val prefsFile = File(context.cacheDir, "emu-drive-restore-${UUID.randomUUID()}.preferences_pb")
        val recoveryFile = File(context.filesDir, "pre-drive-restore.zip")
        try {
            val json = Json { ignoreUnknownKeys = true }
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) { prefsFile }
            val repo = SettingsRepositoryImpl(dataStore)
            val rules = object : UserRuleStore {
                override suspend fun userRules(): List<RuleEntity> = emptyList()
                override suspend fun upsertUserRules(rules: List<RuleEntity>) = Unit
            }
            val settings = SettingsBackupManager(dataStore, json, appVersion = "emu-test", userRules = rules, ruleImporter = RuleImporter(json))
            val backupManager = BackupManager(db, json, context = context)
            val service = DriveBackupService(context, backupManager, settings, repo)

            // Save DARK theme in backup settings, then switch device to LIGHT.
            repo.setTheme(ThemeMode.DARK)
            val settingsBytes = ByteArrayOutputStream().also { settings.exportTo(it) }.toByteArray()
            repo.setTheme(ThemeMode.LIGHT)

            // Insert a newer SMS directly into the real AOSP provider + Room.
            val newerValues = android.content.ContentValues().apply {
                put(Telephony.Sms.ADDRESS, TEST_ADDRESS)
                put(Telephony.Sms.BODY, "synthetic-drive-newer")
                put(Telephony.Sms.DATE, ts + 60_000L)
                put(Telephony.Sms.READ, 1)
                put(Telephony.Sms.SEEN, 1)
                put(Telephony.Sms.SUBSCRIPTION_ID, SubscriptionManager.INVALID_SUBSCRIPTION_ID)
            }
            val newerUri = context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, newerValues)!!
            val newerProviderId = newerUri.lastPathSegment!!.toLong()
            val newerLocalId = db.messageDao().insert(
                MessageEntity(
                    id = 0, threadId = 99, sender = TEST_ADDRESS, normalizedSender = TEST_ADDRESS,
                    body = "synthetic-drive-newer", timestamp = ts + 60_000L,
                    category = Category.PERSONAL, systemSmsId = newerProviderId,
                ),
            )

            val doc = BackupDocument(
                formatVersion = BackupDocument.FORMAT_VERSION,
                createdAt = ts + 10_000L,
                messages = listOf(
                    syntheticBackup(200L, ts, Telephony.Sms.MESSAGE_TYPE_INBOX, "synthetic-drive-in"),
                    syntheticBackup(201L, ts + 5_000L, Telephony.Sms.MESSAGE_TYPE_SENT, "synthetic-drive-out"),
                ),
                accounts = listOf(
                    AccountBackup(id = 3L, accountNumber = "8888", bankName = "EMUBANK", type = "SAVINGS", lastKnownBalance = 4200.0, lastUpdated = ts),
                ),
                transactions = listOf(
                    TransactionBackup(
                        id = 30L, amount = 150.0, type = "DEBIT", accountNumber = "8888",
                        bankName = "EMUBANK", timestamp = ts, category = "OTHER", rawSmsId = 200L,
                    ),
                ),
            )
            val msgBytes = json.encodeToString(BackupDocument.serializer(), doc).toByteArray()
            val preview = DriveBackupService.Preview(2, ts + 10_000L, msgBytes, settingsBytes)

            val result = service.restore(preview, workId = UUID.randomUUID(), restoreSmsProvider = true)
            assertThat(result.messages.needsReview).isFalse()
            assertThat(result.messages.providerInserted).isEqualTo(2)
            assertThat(result.messages.messages).isEqualTo(2)
            assertThat(result.messages.transactions).isEqualTo(1)
            assertThat(repo.theme.first()).isEqualTo(ThemeMode.DARK)
            assertThat(service.hasRecovery()).isTrue()

            // Real AOSP provider holds newer SMS + restored inbox + restored sent (all sub_id = -1).
            val providerRows = queryTestRows()
            assertThat(providerRows).hasSize(3)
            assertThat(providerRows.all { it.second == null || it.second == SubscriptionManager.INVALID_SUBSCRIPTION_ID }).isTrue()
            assertThat(db.messageDao().getAll().any { it.id == newerLocalId }).isTrue()

            // Check the system-wide SMS provider is readable via exact query with preserved direction.
            val types = providerRows.map { it.first }
            assertThat(types).containsExactly(
                Telephony.Sms.MESSAGE_TYPE_INBOX,
                Telephony.Sms.MESSAGE_TYPE_SENT,
                Telephony.Sms.MESSAGE_TYPE_INBOX,
            ).inOrder()
            Log.i(tag, "drive-e2e: providerRows=$providerRows roomCount=${db.messageDao().getAll().size} theme=${repo.theme.first()}")

            // Repeat Drive restore produces zero duplicates.
            val retry = service.restore(preview, workId = UUID.randomUUID(), restoreSmsProvider = true)
            assertThat(retry.messages.needsReview).isFalse()
            assertThat(retry.messages.providerInserted).isEqualTo(0)
            assertThat(retry.messages.transactions).isEqualTo(0)
            assertThat(queryTestRows()).hasSize(3)
            assertThat(db.transactionDao().getAll()).hasSize(1)
        } finally {
            scope.cancel()
            prefsFile.delete()
            recoveryFile.delete()
        }
    }

    @Test
    fun postRestoreCatchUpKeepsBlockedSenderAndKeywordMessagesVisible() = runBlocking {
        val ts = System.currentTimeMillis() - 420_000L
        val json = Json { ignoreUnknownKeys = true }
        val noopStore = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flowOf(emptyPreferences())
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = emptyPreferences()
        }
        val deletedSystemIds = mutableListOf<Long>()
        var binEnabled = true

        val repository = MessageRepositoryImpl(
            database = db,
            categorizer = MessageCategorizer(
                ruleEngine = RuleEngine(),
                senderIdLookup = SenderIdLookup { null },
                contactLookup = ContactLookup { false },
            ),
            bundledRuleLoader = BundledRuleLoader(context, db.ruleDao(), json, noopStore),
            json = json,
            systemSmsDeleter = { ids ->
                deletedSystemIds += ids
                ids.size
            },
            blockedSenders = { setOf(TEST_ADDRESS) },
            blockedKeywords = { setOf("loan offer") },
            recycleBinEnabled = { binEnabled },
        )

        // Restore two messages into the real Android SMS provider and Room:
        // one matching a blocked sender and one matching a blocked keyword.
        val restoredMessages = listOf(
            syntheticBackup(300L, ts, Telephony.Sms.MESSAGE_TYPE_INBOX, "synthetic-restored-blocked-sender"),
            syntheticBackup(301L, ts + 5_000L, Telephony.Sms.MESSAGE_TYPE_INBOX, "synthetic loan offer restored"),
        )
        val restoreOutcome = SmsRestoreSession(context, db, journal).apply(UUID.randomUUID(), restoredMessages)
        assertThat(restoreOutcome.needsReview).isFalse()
        assertThat(restoreOutcome.inserted).isEqualTo(2)
        assertThat(queryTestRows()).hasSize(2)

        // Also place unlinked messages directly in Android's SMS provider:
        // two from the blocked sender and one keyword-blocked message from a
        // NON-blocked sender.
        fun insertUnlinked(address: String, body: String, date: Long): Long {
            val values = android.content.ContentValues().apply {
                put(Telephony.Sms.ADDRESS, address)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.DATE, date)
                put(Telephony.Sms.READ, 1)
                put(Telephony.Sms.SEEN, 1)
                put(Telephony.Sms.SUBSCRIPTION_ID, SubscriptionManager.INVALID_SUBSCRIPTION_ID)
            }
            return context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values)!!.lastPathSegment!!.toLong()
        }
        val unlinkedBinOnId = insertUnlinked(TEST_ADDRESS, "synthetic loan offer bin-on", ts + 10_000L)
        val unlinkedBinOffId = insertUnlinked(TEST_ADDRESS, "synthetic loan offer bin-off", ts + 15_000L)
        val unlinkedKeywordOnlyId = insertUnlinked(TEST_ADDRESS_UNBLOCKED, "synthetic loan offer unblocked sender", ts + 20_000L)

        val snapshot = repository.rulesSnapshot()
        // Run catch-up import with recycle bin ON.
        binEnabled = true
        val restoredSystemIds = db.messageDao().getAll().mapNotNull { it.systemSmsId }
        val pageBinOn = listOf(
            ImportedSmsRow(
                systemSmsId = restoredSystemIds[0],
                sender = TEST_ADDRESS,
                body = "synthetic-restored-blocked-sender",
                timestampMs = ts,
                isRead = true,
                enriched = repository.classify(snapshot, TEST_ADDRESS, "synthetic-restored-blocked-sender", ts),
                delivered = false,
            ),
            ImportedSmsRow(
                systemSmsId = unlinkedBinOnId,
                sender = TEST_ADDRESS,
                body = "synthetic loan offer bin-on",
                timestampMs = ts + 10_000L,
                isRead = true,
                enriched = repository.classify(snapshot, TEST_ADDRESS, "synthetic loan offer bin-on", ts + 10_000L),
                delivered = false,
            ),
            ImportedSmsRow(
                systemSmsId = unlinkedKeywordOnlyId,
                sender = TEST_ADDRESS_UNBLOCKED,
                body = "synthetic loan offer unblocked sender",
                timestampMs = ts + 20_000L,
                isRead = true,
                enriched = repository.classify(snapshot, TEST_ADDRESS_UNBLOCKED, "synthetic loan offer unblocked sender", ts + 20_000L),
                delivered = false,
            ),
        )
        repository.persistImportedPage(pageBinOn)

        // Run catch-up import with recycle bin OFF.
        binEnabled = false
        val pageBinOff = listOf(
            ImportedSmsRow(
                systemSmsId = restoredSystemIds[1],
                sender = TEST_ADDRESS,
                body = "synthetic loan offer restored",
                timestampMs = ts + 5_000L,
                isRead = true,
                enriched = repository.classify(snapshot, TEST_ADDRESS, "synthetic loan offer restored", ts + 5_000L),
                delivered = false,
            ),
            ImportedSmsRow(
                systemSmsId = unlinkedBinOffId,
                sender = TEST_ADDRESS,
                body = "synthetic loan offer bin-off",
                timestampMs = ts + 15_000L,
                isRead = true,
                enriched = repository.classify(snapshot, TEST_ADDRESS, "synthetic loan offer bin-off", ts + 15_000L),
                delivered = false,
            ),
        )
        repository.persistImportedPage(pageBinOff)

        // Nothing may be deleted from Android's SMS store or moved to the bin.
        assertThat(deletedSystemIds).isEmpty()
        assertThat(queryTestRows(TEST_ADDRESS)).hasSize(4)
        assertThat(queryTestRows(TEST_ADDRESS_UNBLOCKED)).hasSize(1)
        assertThat(repository.observeBin().first()).isEmpty()
        // observeInbox returns one row per conversation (latest message), so
        // inspect each conversation's messages via observeThread.
        val inbox = repository.observeInbox(null, false).first()
        assertThat(inbox.map { it.sender }).containsAtLeast(TEST_ADDRESS, TEST_ADDRESS_UNBLOCKED)
        val blockedThreadId = inbox.single { it.sender == TEST_ADDRESS }.threadId
        val unblockedThreadId = inbox.single { it.sender == TEST_ADDRESS_UNBLOCKED }.threadId
        val blockedThreadBodies = repository.observeThread(blockedThreadId).first().map { it.body }
        val unblockedThreadMessages = repository.observeThread(unblockedThreadId).first()
        assertThat(blockedThreadBodies).containsExactly(
            "synthetic-restored-blocked-sender",
            "synthetic loan offer restored",
            "synthetic loan offer bin-on",
            "synthetic loan offer bin-off",
        )
        assertThat(unblockedThreadMessages).hasSize(1)
        assertThat(unblockedThreadMessages.single().body).isEqualTo("synthetic loan offer unblocked sender")
        assertThat(unblockedThreadMessages.single().isBlockedSender).isFalse()
    }

    @Test
    fun androidFirstBackupReadsRealProviderAndRoundTripsThroughRestore() = runBlocking {
        val ts = System.currentTimeMillis() - 480_000L
        val json = Json { ignoreUnknownKeys = true }
        val backupManager = BackupManager(db, json, context = context)

        fun insertRaw(type: Int, body: String, date: Long, read: Int, dateSent: Long = 0L): Long {
            val values = android.content.ContentValues().apply {
                put(Telephony.Sms.ADDRESS, TEST_ADDRESS)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.DATE, date)
                put(Telephony.Sms.TYPE, type)
                put(Telephony.Sms.READ, read)
                put(Telephony.Sms.SEEN, 1)
                put(Telephony.Sms.SUBSCRIPTION_ID, SubscriptionManager.INVALID_SUBSCRIPTION_ID)
                if (dateSent > 0L) put(Telephony.Sms.DATE_SENT, dateSent)
            }
            return context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)!!.lastPathSegment!!.toLong()
        }

        // Inbox (matched in Room with enrichment), Sent (missing from Room), and Draft (excluded).
        val inboxId = insertRaw(Telephony.Sms.MESSAGE_TYPE_INBOX, "synthetic-backup-in", ts, read = 0, dateSent = ts - 1_500L)
        insertRaw(Telephony.Sms.MESSAGE_TYPE_SENT, "synthetic-backup-out", ts + 5_000L, read = 1)
        insertRaw(Telephony.Sms.MESSAGE_TYPE_DRAFT, "synthetic-backup-draft", ts + 10_000L, read = 1)

        db.messageDao().insert(
            MessageEntity(
                id = 0, threadId = 1, sender = TEST_ADDRESS, normalizedSender = TEST_ADDRESS,
                body = "synthetic-backup-in", timestamp = ts, isRead = true, isArchived = true,
                category = Category.IMPORTANT, systemSmsId = inboxId,
            ),
        )
        // PostBox-only row (no Android SMS entry) must be excluded from Android-first SMS backup.
        db.messageDao().insert(
            MessageEntity(
                id = 0, threadId = 2, sender = TEST_ADDRESS, normalizedSender = TEST_ADDRESS,
                body = "synthetic-postbox-only", timestamp = ts + 15_000L,
                category = Category.PERSONAL, systemSmsId = null,
            ),
        )

        val out = ByteArrayOutputStream()
        backupManager.exportTo(out, preferAndroidSmsSource = true)
        val payload = out.toByteArray()
        val doc = json.decodeFromString(BackupDocument.serializer(), out.toString(Charsets.UTF_8.name()))

        // Scope: received and sent SMS only (draft + PostBox-only excluded).
        assertThat(doc.messages).hasSize(2)
        val exportedIn = doc.messages.single { it.body == "synthetic-backup-in" }
        val exportedOut = doc.messages.single { it.body == "synthetic-backup-out" }
        assertThat(exportedIn.smsType).isEqualTo(Telephony.Sms.MESSAGE_TYPE_INBOX)
        assertThat(exportedIn.isRead).isFalse()
        assertThat(exportedIn.sourceDateSent).isEqualTo(ts - 1_500L)
        assertThat(exportedIn.category).isEqualTo(Category.IMPORTANT.name)
        assertThat(exportedIn.isArchived).isTrue()
        assertThat(exportedOut.smsType).isEqualTo(Telephony.Sms.MESSAGE_TYPE_SENT)
        assertThat(exportedOut.isRead).isTrue()

        // Simulate restoring onto a clean phone (empty provider + empty Room).
        cleanupSyntheticRows()
        db.clearAllTables()
        val restoreResult = backupManager.importFromWithSmsProvider(payload.inputStream(), UUID.randomUUID())
        assertThat(restoreResult.needsReview).isFalse()
        assertThat(restoreResult.providerInserted).isEqualTo(2)
        assertThat(restoreResult.messages).isEqualTo(2)

        val restoredProvider = queryTestRows(TEST_ADDRESS)
        assertThat(restoredProvider.map { it.first }).containsExactly(
            Telephony.Sms.MESSAGE_TYPE_INBOX,
            Telephony.Sms.MESSAGE_TYPE_SENT,
        ).inOrder()
        val restoredRoomIn = db.messageDao().getAll().single { it.body == "synthetic-backup-in" }
        assertThat(restoredRoomIn.category).isEqualTo(Category.IMPORTANT)
        assertThat(restoredRoomIn.isArchived).isTrue()
        assertThat(restoredRoomIn.isRead).isFalse()
        assertThat(db.messageDao().getAll().single { it.body == "synthetic-backup-out" }.isOutgoing).isTrue()
    }

    companion object {
        private const val TEST_ADDRESS = "POSTBOXTEST"
        private const val TEST_ADDRESS_UNBLOCKED = "POSTBOXOK"
    }
}
