package app.clearsms.data.backup

import android.app.role.RoleManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.clearsms.data.db.ClearSmsDatabase
import app.clearsms.data.db.MessageEntity
import app.clearsms.domain.model.Category
import com.google.common.truth.Truth.assertThat
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class SmsRestoreSessionTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: ClearSmsDatabase
    private lateinit var journal: SmsRestoreJournal
    private val work = UUID.fromString("e489d43a-0450-47ce-9ad7-6b5ca495d9ab")

    @Before fun setUp() {
        context.deleteDatabase("sms-restore-journal.db")
        db = Room.inMemoryDatabaseBuilder(context, ClearSmsDatabase::class.java)
            .allowMainThreadQueries().build()
        journal = SmsRestoreJournal(context)
        RestoreApplierProvider.rows.clear()
        RestoreApplierProvider.commitThenThrow = false
        RestoreApplierProvider.overrideSubscription = false
        Robolectric.setupContentProvider(RestoreApplierProvider::class.java, "sms")
        shadowOf(context.getSystemService(RoleManager::class.java)).addHeldRole(RoleManager.ROLE_SMS)
    }
    @After fun tearDown() {
        db.close()
        journal.close()
        context.deleteDatabase("sms-restore-journal.db")
        shadowOf(context.getSystemService(RoleManager::class.java)).removeHeldRole(RoleManager.ROLE_SMS)
    }

    private fun backup(id: Long, date: Long, type: Int?) = MessageBackup(
        id = id, threadId = 23, sender = "SENDER", normalizedSender = "SENDER",
        body = "synthetic", timestamp = date, isRead = true, isArchived = false,
        category = "PERSONAL", smsType = type, sourceSubscriptionId = 999,
    )

    @Test fun reconcilesExistingAndSentSmsWithoutInventingSimOrDuplicatingOnRetry() = runBlocking {
        RestoreApplierProvider.addExisting(1, "SENDER", "synthetic", 1000, 1)
        val messages = listOf(backup(100, 1000, 1), backup(101, 2000, 2), backup(102, 3000, null))
        val session = SmsRestoreSession(context, db, journal)
        val first = session.apply(work, messages)
        assertThat(first.linked).isEqualTo(3)
        assertThat(first.inserted).isEqualTo(1)
        assertThat(first.roomOnly).isEqualTo(1)
        assertThat(first.deferred).isEqualTo(0)
        assertThat(first.unfinishedJournalRows).isEmpty()
        assertThat(first.needsReview).isFalse()
        // Provider only has existing (100) + restored sent (101); PostBox-only row (102) stays out of provider.
        assertThat(RestoreApplierProvider.rows).hasSize(2)
        val sent = db.messageDao().getById(first.localIds.getValue(101))!!
        assertThat(sent.isOutgoing).isTrue()
        assertThat(sent.subscriptionId).isNull()
        val roomOnlyRow = db.messageDao().getById(first.localIds.getValue(102))!!
        assertThat(roomOnlyRow.systemSmsId).isNull()
        assertThat(roomOnlyRow.subscriptionId).isNull()
        val second = session.apply(work, messages)
        assertThat(second.linked).isEqualTo(3)
        assertThat(second.inserted).isEqualTo(0)
        assertThat(second.roomOnly).isEqualTo(1)
        assertThat(second.deferred).isEqualTo(0)
        assertThat(RestoreApplierProvider.rows).hasSize(2)
        assertThat(db.messageDao().getAll()).hasSize(3)
    }

    @Test fun duplicateBackupRowsRestoreOnEmptyStoreAndSkipWhenUnownedRowExists() = runBlocking {
        val dupMessages = listOf(backup(100, 1000, 1), backup(101, 1000, 1))
        val session = SmsRestoreSession(context, db, journal)
        val first = session.apply(work, dupMessages)
        assertThat(first.needsReview).isFalse()
        assertThat(first.linked).isEqualTo(2)
        assertThat(first.inserted).isEqualTo(2)
        assertThat(first.deferred).isEqualTo(0)
        assertThat(RestoreApplierProvider.rows).hasSize(2)
        assertThat(db.messageDao().getAll()).hasSize(2)

        // Repeat with the same work id does not duplicate provider or Room rows.
        val retry = session.apply(work, dupMessages)
        assertThat(retry.needsReview).isFalse()
        assertThat(retry.linked).isEqualTo(2)
        assertThat(retry.inserted).isEqualTo(0)
        assertThat(RestoreApplierProvider.rows).hasSize(2)
        assertThat(db.messageDao().getAll()).hasSize(2)

        // A fresh work item seeing already-existing provider rows defers duplicates safely.
        val otherWork = UUID.fromString("11111111-2222-3333-4444-555555555555")
        val secondWork = session.apply(otherWork, dupMessages)
        assertThat(secondWork.needsReview).isFalse()
        assertThat(secondWork.deferred).isEqualTo(2)
        assertThat(secondWork.deferredDuplicate).isEqualTo(2)
        assertThat(secondWork.linked).isEqualTo(0)
        assertThat(RestoreApplierProvider.rows).hasSize(2)
        assertThat(db.messageDao().getAll()).hasSize(2)
    }

    @Test fun deletedLocalMessageIsNotInsertedIntoProvider() = runBlocking {
        db.messageDao().insert(MessageEntity(
            id = 0, threadId = 1, sender = "SENDER", normalizedSender = "SENDER",
            body = "synthetic", timestamp = 1000, category = Category.PERSONAL, deletedAt = 42,
        ))
        val result = SmsRestoreSession(context, db, journal).apply(work, listOf(backup(100, 1000, 1)))
        assertThat(result.needsReview).isFalse()
        assertThat(result.deferred).isEqualTo(1)
        assertThat(result.deferredDeleted).isEqualTo(1)
        assertThat(result.deferredDuplicate).isEqualTo(0)
        assertThat(result.deferredConflict).isEqualTo(0)
        assertThat(result.deferredBackupIds).containsExactly(100L)
        assertThat(RestoreApplierProvider.rows).isEmpty()
    }

    @Test fun providerInventingSimContinuesAndCountsUnverifiedAttribution() = runBlocking {
        RestoreApplierProvider.overrideSubscription = true
        val messages = listOf(backup(100, 1000, 1), backup(101, 2000, 2))
        val result = SmsRestoreSession(context, db, journal).apply(work, messages)
        assertThat(result.needsReview).isFalse()
        assertThat(result.linked).isEqualTo(2)
        assertThat(result.providerAssignedSim).isEqualTo(2)
        assertThat(result.unfinishedJournalRows).isEmpty()
        assertThat(RestoreApplierProvider.rows).hasSize(2)
        assertThat(db.messageDao().getAll().map { it.subscriptionId }).containsExactly(null, null)
        Unit
    }

    @Test fun uncertainProviderCommitIsNeverRepeated() = runBlocking {
        RestoreApplierProvider.commitThenThrow = true
        val session = SmsRestoreSession(context, db, journal)
        val messages = listOf(backup(100, 1000, 1))
        val first = session.apply(work, messages)
        assertThat(first.needsReview).isTrue()
        assertThat(first.unfinishedJournalRows).containsExactly(
            SmsRestoreJournal.Record(100, SmsRestoreJournal.Phase.PENDING, null),
        )
        RestoreApplierProvider.commitThenThrow = false
        assertThat(session.apply(work, messages).needsReview).isTrue()
        assertThat(RestoreApplierProvider.rows).hasSize(1)
        assertThat(db.messageDao().getAll()).isEmpty()
    }

    @Test fun resumingAppliedRowLinksWithoutDoubleCountingInsert() = runBlocking {
        RestoreApplierProvider.addExisting(5, "SENDER", "synthetic", 2000, 2)
        journal.begin(work, 101)
        journal.markApplied(work, 101, 5)
        val result = SmsRestoreSession(context, db, journal).apply(work, listOf(backup(101, 2000, 2)))
        assertThat(result.needsReview).isFalse()
        assertThat(result.linked).isEqualTo(1)
        assertThat(result.inserted).isEqualTo(0)
        assertThat(result.unfinishedJournalRows).isEmpty()
        assertThat(journal.entry(work, 101))
            .isEqualTo(SmsRestoreJournal.Entry(SmsRestoreJournal.Phase.LINKED, 5))
    }
}
