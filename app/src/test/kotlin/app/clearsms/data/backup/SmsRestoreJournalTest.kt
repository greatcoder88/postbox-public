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
}
