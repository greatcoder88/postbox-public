package app.clearsms.data.backup

import android.content.Context
import android.provider.Telephony
import android.telephony.SubscriptionManager
import android.util.Log
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.clearsms.data.db.ClearSmsDatabase
import app.clearsms.data.db.MessageEntity
import app.clearsms.domain.model.Category
import app.clearsms.sms.DefaultSmsAppHelper
import com.google.common.truth.Truth.assertThat
import java.util.UUID
import kotlinx.coroutines.runBlocking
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
            "${Telephony.Sms.ADDRESS} = ?",
            arrayOf(TEST_ADDRESS),
        )
    }

    private fun queryTestRows(): List<Pair<Int, Int?>> {
        val out = mutableListOf<Pair<Int, Int?>>()
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms.TYPE, Telephony.Sms.SUBSCRIPTION_ID),
            "${Telephony.Sms.ADDRESS} = ?",
            arrayOf(TEST_ADDRESS),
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

        // Unknown direction must never be written into the Android SMS provider.
        assertThat(outcome.unknownDirection).isEqualTo(1)
        assertThat(outcome.deferredBackupIds).contains(3L)

        // If the AOSP provider kept INVALID_SUBSCRIPTION_ID (-1), restore completes
        // cleanly with both messages visible in provider and Room and no duplicates on retry.
        // If the AOSP provider silently overrode sub_id with a default SIM (>= 0),
        // SmsRestoreSession must halt for review without writing a guessed SIM into Room.
        val firstRowSub = providerRows.firstOrNull()?.second
        if (firstRowSub != null && firstRowSub >= 0) {
            Log.w(tag, "AOSP provider overrode INVALID_SUBSCRIPTION_ID with sub_id=$firstRowSub")
            assertThat(outcome.needsReview).isTrue()
            assertThat(db.messageDao().getAll()).isEmpty()
        } else {
            assertThat(firstRowSub == null || firstRowSub == SubscriptionManager.INVALID_SUBSCRIPTION_ID).isTrue()
            assertThat(outcome.needsReview).isFalse()
            assertThat(outcome.linked).isEqualTo(2)
            assertThat(outcome.inserted).isEqualTo(2)
            assertThat(providerRows).hasSize(2)
            assertThat(providerRows.map { it.first }).containsExactly(
                Telephony.Sms.MESSAGE_TYPE_INBOX,
                Telephony.Sms.MESSAGE_TYPE_SENT,
            ).inOrder()
            assertThat(db.messageDao().getById(outcome.localIds.getValue(1L))!!.isOutgoing).isFalse()
            assertThat(db.messageDao().getById(outcome.localIds.getValue(2L))!!.isOutgoing).isTrue()
            assertThat(db.messageDao().getById(outcome.localIds.getValue(1L))!!.subscriptionId).isNull()
            assertThat(db.messageDao().getById(outcome.localIds.getValue(2L))!!.subscriptionId).isNull()

            // Repeat restore must not duplicate provider or Room rows.
            val retry = session.apply(work, messages)
            assertThat(retry.needsReview).isFalse()
            assertThat(retry.inserted).isEqualTo(0)
            assertThat(retry.linked).isEqualTo(2)
            assertThat(queryTestRows()).hasSize(2)
            assertThat(db.messageDao().getAll()).hasSize(2)
        }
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
        assertThat(outcome.needsReview).isTrue()
        assertThat(queryTestRows()).isEmpty()
    }

    @Test
    fun duplicateBackupRowsAreDeferredOnRealProvider() = runBlocking {
        val ts = System.currentTimeMillis() - 180_000L
        val outcome = SmsRestoreSession(context, db, journal).apply(
            work,
            listOf(
                syntheticBackup(20, ts, Telephony.Sms.MESSAGE_TYPE_INBOX, "synthetic-dup"),
                syntheticBackup(21, ts, Telephony.Sms.MESSAGE_TYPE_INBOX, "synthetic-dup"),
            ),
        )
        assertThat(outcome.deferred).isEqualTo(2)
        assertThat(outcome.linked).isEqualTo(0)
        assertThat(queryTestRows()).isEmpty()
    }

    companion object {
        private const val TEST_ADDRESS = "POSTBOXTEST"
    }
}
