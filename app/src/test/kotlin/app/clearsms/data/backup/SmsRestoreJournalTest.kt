package app.clearsms.data.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SmsRestoreJournalTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val work = UUID.fromString("30c8dc5e-88d6-469a-94a8-711a0cf78a01")
    private lateinit var journal: SmsRestoreJournal

    @Before
    fun setUp() {
        context.deleteDatabase("sms-restore-journal.db")
        journal = SmsRestoreJournal(context)
    }

    @After
    fun tearDown() {
        journal.close()
        context.deleteDatabase("sms-restore-journal.db")
    }

    @Test
    fun pendingSurvivesRestartAndCannotBeStartedTwice() {
        assertThat(journal.begin(work, 42)).isTrue()
        journal.close()
        journal = SmsRestoreJournal(context)
        assertThat(journal.entry(work, 42))
            .isEqualTo(SmsRestoreJournal.Entry(SmsRestoreJournal.Phase.PENDING, null))
        assertThat(journal.begin(work, 42)).isFalse()
    }

    @Test
    fun appliedAndLinkedRequireValidOrderedTransitions() {
        journal.begin(work, 42)
        assertThrows(IllegalStateException::class.java) { journal.markLinked(work, 42) }
        journal.markApplied(work, 42, 987)
        journal.close()
        journal = SmsRestoreJournal(context)
        assertThat(journal.entry(work, 42))
            .isEqualTo(SmsRestoreJournal.Entry(SmsRestoreJournal.Phase.APPLIED, 987))
        assertThrows(IllegalStateException::class.java) { journal.markApplied(work, 42, 987) }
        journal.markLinked(work, 42)
        assertThat(journal.entry(work, 42))
            .isEqualTo(SmsRestoreJournal.Entry(SmsRestoreJournal.Phase.LINKED, 987))
    }

    @Test
    fun separateWorksDoNotConflictAndInvalidIdsAreRejected() {
        val other = UUID.fromString("1730e66a-408b-40ac-8031-1018d2cc7a68")
        assertThat(journal.begin(work, 42)).isTrue()
        assertThat(journal.begin(other, 42)).isTrue()
        assertThrows(IllegalArgumentException::class.java) { journal.begin(work, 0) }
        assertThrows(IllegalArgumentException::class.java) { journal.markApplied(work, 42, -1) }
    }

    @Test
    fun reportsEntriesAndPhaseCountsWithoutCrossWorkLeakage() {
        val other = UUID.fromString("1730e66a-408b-40ac-8031-1018d2cc7a68")
        journal.begin(work, 10)
        journal.begin(work, 20)
        journal.markApplied(work, 20, 200)
        journal.begin(work, 30)
        journal.markApplied(work, 30, 300)
        journal.markLinked(work, 30)
        journal.begin(other, 99)

        assertThat(journal.entriesForWork(work)).containsExactly(
            SmsRestoreJournal.Record(10, SmsRestoreJournal.Phase.PENDING, null),
            SmsRestoreJournal.Record(20, SmsRestoreJournal.Phase.APPLIED, 200),
            SmsRestoreJournal.Record(30, SmsRestoreJournal.Phase.LINKED, 300),
        ).inOrder()
        assertThat(journal.countsByPhase(work)).containsExactly(
            SmsRestoreJournal.Phase.PENDING, 1,
            SmsRestoreJournal.Phase.APPLIED, 1,
            SmsRestoreJournal.Phase.LINKED, 1,
        )
        assertThat(journal.hasUnfinishedWork(work)).isTrue()

        journal.markApplied(work, 10, 100)
        journal.markLinked(work, 10)
        journal.markLinked(work, 20)
        assertThat(journal.hasUnfinishedWork(work)).isFalse()
    }
    @Test
    fun emptyBaselineIsDurableAndCannotBeChangedOnRetry() {
        assertThat(journal.recordEmptyBaseline(work, true)).isTrue()
        journal.begin(work, 42)
        journal.close()
        journal = SmsRestoreJournal(context)
        assertThat(journal.recordEmptyBaseline(work, false)).isTrue()
        assertThat(journal.entry(work, 42)?.phase).isEqualTo(SmsRestoreJournal.Phase.PENDING)
    }

    @Test
    fun populatedOrAlreadyStartedWorkCannotBecomeEmptyBaseline() {
        val other = UUID.fromString("1730e66a-408b-40ac-8031-1018d2cc7a68")
        assertThat(journal.recordEmptyBaseline(work, false)).isFalse()
        assertThat(journal.recordEmptyBaseline(work, true)).isFalse()
        journal.begin(other, 42)
        assertThat(journal.recordEmptyBaseline(other, true)).isFalse()
    }

    @Test
    fun versionOneJournalMigrationRetainsUnfinishedRestore() {
        journal.close()
        context.deleteDatabase("sms-restore-journal.db")
        val old = context.openOrCreateDatabase("sms-restore-journal.db", Context.MODE_PRIVATE, null)
        old.execSQL("CREATE TABLE restore_items (work_id TEXT NOT NULL, backup_id INTEGER NOT NULL, " +
            "phase TEXT NOT NULL, provider_id INTEGER, PRIMARY KEY(work_id, backup_id))")
        old.execSQL("INSERT INTO restore_items(work_id, backup_id, phase) VALUES (?, ?, ?)",
            arrayOf<Any>(work.toString(), 42, "PENDING"))
        old.version = 1
        old.close()
        journal = SmsRestoreJournal(context)
        assertThat(journal.entry(work, 42)?.phase).isEqualTo(SmsRestoreJournal.Phase.PENDING)
        assertThat(journal.recordEmptyBaseline(work, true)).isFalse()
    }

}
