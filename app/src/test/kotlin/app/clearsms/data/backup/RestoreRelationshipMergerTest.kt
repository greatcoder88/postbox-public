package app.clearsms.data.backup

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.clearsms.data.db.AccountEntity
import app.clearsms.data.db.ClearSmsDatabase
import app.clearsms.data.db.ThreadPinEntity
import app.clearsms.data.rules.RuleSources
import app.clearsms.domain.model.AccountType
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RestoreRelationshipMergerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: ClearSmsDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, ClearSmsDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun remapsMessageAndAccountIdsAndDefersUnlinkedRows() = runBlocking {
        val existingAccountId = db.accountDao().insert(
            AccountEntity(
                id = 0,
                accountNumber = "1234",
                bankName = "HDFC",
                type = AccountType.SAVINGS,
                lastKnownBalance = 5000.0,
                lastUpdated = 2000L,
            ),
        )
        db.threadPinDao().upsertAll(listOf(ThreadPinEntity("EXISTING", 10L)))

        val doc = BackupDocument(
            createdAt = 1000L,
            accounts = listOf(
                AccountBackup(
                    id = 99,
                    accountNumber = "1234",
                    bankName = "HDFC",
                    type = "SAVINGS",
                    lastKnownBalance = 100.0,
                    lastUpdated = 1000L,
                ),
            ),
            transactions = listOf(
                TransactionBackup(
                    id = 50,
                    amount = 250.0,
                    type = "DEBIT",
                    accountNumber = "1234",
                    bankName = "HDFC",
                    timestamp = 1500L,
                    category = "OTHER",
                    rawSmsId = 100L,
                ),
                TransactionBackup(
                    id = 51,
                    amount = 99.0,
                    type = "DEBIT",
                    accountNumber = "1234",
                    bankName = "HDFC",
                    timestamp = 1600L,
                    category = "OTHER",
                    rawSmsId = 999L,
                ),
            ),
            reminders = listOf(
                ReminderBackup(
                    id = 60,
                    type = "CREDIT_CARD",
                    dueDate = 3000L,
                    totalDue = 400.0,
                    accountLast4 = "1234",
                    bankName = "HDFC",
                    rawSmsId = 100L,
                    createdAt = 1500L,
                    dismissedAt = 1700L,
                ),
                ReminderBackup(
                    id = 61,
                    type = "CREDIT_CARD",
                    rawSmsId = 999L,
                    createdAt = 1600L,
                ),
            ),
            rules = listOf(
                RuleBackup("r1", "User Rule", 1, "{}", "{}", true, RuleSources.USER, 10L),
                RuleBackup("r2", "Fake Builtin", 1, "{}", "{}", false, RuleSources.BUILTIN, 10L),
            ),
            pins = listOf(
                PinBackup("EXISTING", 999L),
                PinBackup("NEWPIN", 20L),
            ),
        )

        val merger = RestoreRelationshipMerger(db)
        val first = merger.merge(doc, mapOf(100L to 777L))
        assertThat(first.accountsMerged).isEqualTo(0)
        assertThat(first.transactionsMerged).isEqualTo(1)
        assertThat(first.transactionsDeferred).isEqualTo(1)
        assertThat(first.remindersMerged).isEqualTo(1)
        assertThat(first.remindersDeferred).isEqualTo(1)
        assertThat(first.rulesMerged).isEqualTo(1)
        assertThat(first.pinsMerged).isEqualTo(1)

        // Newer existing balance preserved.
        assertThat(db.accountDao().findById(existingAccountId)!!.lastKnownBalance).isEqualTo(5000.0)
        // Remapped transaction points at target message and target account.
        val tx = db.transactionDao().getAll().single()
        assertThat(tx.rawSmsId).isEqualTo(777L)
        assertThat(tx.accountId).isEqualTo(existingAccountId)
        // Remapped reminder preserves dismissal.
        val reminder = db.reminderDao().getAll().single()
        assertThat(reminder.rawSmsId).isEqualTo(777L)
        assertThat(reminder.dismissedAt).isEqualTo(1700L)
        // Existing pin timestamp preserved.
        assertThat(db.threadPinDao().getAll().associate { it.normalizedSender to it.pinnedAt })
            .containsExactly("EXISTING", 10L, "NEWPIN", 20L)

        // Repeat merge is idempotent.
        val second = merger.merge(doc, mapOf(100L to 777L))
        assertThat(second.transactionsMerged).isEqualTo(0)
        assertThat(second.remindersMerged).isEqualTo(0)
        assertThat(second.rulesMerged).isEqualTo(0)
        assertThat(second.pinsMerged).isEqualTo(0)
        assertThat(db.transactionDao().getAll()).hasSize(1)
        assertThat(db.reminderDao().getAll()).hasSize(1)
    }
}
