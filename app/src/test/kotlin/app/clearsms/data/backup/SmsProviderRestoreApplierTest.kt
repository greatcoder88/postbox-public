package app.clearsms.data.backup

import android.app.role.RoleManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.Telephony
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import java.io.IOException
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class SmsProviderRestoreApplierTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val work = UUID.fromString("e489d43a-0450-47ce-9ad7-6b5ca495d9ab")
    private val key = SmsRestorePlanner.Key("SENDER", "synthetic", 1234)
    private val row = SmsRestorePlanner.BackupRow(1, key, 1)
    private lateinit var journal: SmsRestoreJournal
    private lateinit var applier: SmsProviderRestoreApplier

    @Before
    fun setUp() {
        context.deleteDatabase("sms-restore-journal.db")
        journal = SmsRestoreJournal(context)
        applier = SmsProviderRestoreApplier(context, journal)
        RestoreApplierProvider.rows.clear()
        RestoreApplierProvider.commitThenThrow = false
        RestoreApplierProvider.overrideSubscription = false
        Robolectric.setupContentProvider(RestoreApplierProvider::class.java, "sms")
        shadowOf(context.getSystemService(RoleManager::class.java)).addHeldRole(RoleManager.ROLE_SMS)
    }

    @After
    fun tearDown() {
        journal.close()
        context.deleteDatabase("sms-restore-journal.db")
        val roleManager = context.getSystemService(RoleManager::class.java)
        if (roleManager.isRoleHeld(RoleManager.ROLE_SMS)) {
            shadowOf(roleManager).removeHeldRole(RoleManager.ROLE_SMS)
        }
    }

    @Test
    fun restoresIncomingWithoutSendingOrInventingSimAndDoesNotRepeat() {
        val first = applier.apply(work, row, listOf(row), isRead = false, dateSent = 1000)
        assertThat(first).isEqualTo(SmsProviderRestoreApplier.Result.Applied(1, 1, insertedNow = true))
        val saved = RestoreApplierProvider.rows.single()
        assertThat(saved.getAsInteger(Telephony.Sms.TYPE)).isEqualTo(1)
        assertThat(saved.getAsInteger(Telephony.Sms.READ)).isEqualTo(0)
        assertThat(saved.getAsInteger(Telephony.Sms.SEEN)).isEqualTo(1)
        assertThat(saved.getAsLong(Telephony.Sms.DATE_SENT)).isEqualTo(1000)
        assertThat(saved.getAsInteger(Telephony.Sms.SUBSCRIPTION_ID)).isEqualTo(-1)
        assertThat(applier.apply(work, row, listOf(row), false, 1000))
            .isEqualTo(SmsProviderRestoreApplier.Result.Applied(1, 1, insertedNow = false))
        assertThat(RestoreApplierProvider.rows).hasSize(1)
    }

    @Test
    fun restoresSentTimestampWithoutDispatchingMessage() {
        val sent = SmsRestorePlanner.BackupRow(2, key, 2)
        assertThat(applier.apply(work, sent, listOf(sent), true, 1200))
            .isEqualTo(SmsProviderRestoreApplier.Result.Applied(1, 2, insertedNow = true))
        val saved = RestoreApplierProvider.rows.single()
        assertThat(saved.getAsInteger(Telephony.Sms.TYPE)).isEqualTo(2)
        assertThat(saved.getAsLong(Telephony.Sms.DATE_SENT)).isEqualTo(1200)
        assertThat(saved.getAsInteger(Telephony.Sms.SUBSCRIPTION_ID)).isEqualTo(-1)
    }

    @Test
    fun existingSmsIsNotReinsertedAndUnknownDirectionIsDeferred() {
        RestoreApplierProvider.addExisting(1, "SENDER", "synthetic", 1234, 1)
        assertThat(applier.apply(work, row, listOf(row), true, null))
            .isEqualTo(SmsProviderRestoreApplier.Result.Existing(1, 1))
        assertThat(RestoreApplierProvider.rows).hasSize(1)
        val unknown = SmsRestorePlanner.BackupRow(2, key.copy(date = 2000), null)
        assertThat(applier.apply(work, unknown, listOf(unknown), true, null))
            .isEqualTo(SmsProviderRestoreApplier.Result.Deferred(SmsRestorePlanner.Reason.UNKNOWN_DIRECTION))
    }

    @Test
    fun stalePrefetchedSnapshotStillRechecksProviderBeforeInsert() {
        RestoreApplierProvider.addExisting(7, "SENDER", "synthetic", 1234, 1)
        val result = applier.apply(
            work,
            row,
            listOf(row),
            isRead = true,
            dateSent = null,
            prefetchedSnapshot = emptyList(),
        )
        assertThat(result).isEqualTo(SmsProviderRestoreApplier.Result.Existing(7, 1))
        assertThat(RestoreApplierProvider.rows).hasSize(1)
        assertThat(journal.entry(work, row.id)).isNull()
    }

    @Test
    fun providerCommitThenExceptionRequiresReviewWithoutRetry() {
        RestoreApplierProvider.commitThenThrow = true
        assertThat(applier.apply(work, row, listOf(row), true, null))
            .isEqualTo(SmsProviderRestoreApplier.Result.ReviewRequired)
        assertThat(journal.entry(work, 1)?.phase).isEqualTo(SmsRestoreJournal.Phase.PENDING)
        RestoreApplierProvider.commitThenThrow = false
        assertThat(applier.apply(work, row, listOf(row), true, null))
            .isEqualTo(SmsProviderRestoreApplier.Result.ReviewRequired)
        assertThat(RestoreApplierProvider.rows).hasSize(1)
    }

    @Test
    fun missingRoleDoesNotWrite() {
        shadowOf(context.getSystemService(RoleManager::class.java)).removeHeldRole(RoleManager.ROLE_SMS)
        assertThrows(IOException::class.java) { applier.apply(work, row, listOf(row), true, null) }
        assertThat(RestoreApplierProvider.rows).isEmpty()
    }
}

class RestoreApplierProvider : ContentProvider() {
    companion object {
        val rows = mutableListOf<ContentValues>()
        var commitThenThrow = false
        var overrideSubscription = false
        fun addExisting(id: Long, address: String, body: String, date: Long, type: Int) {
            rows += ContentValues().apply {
                put(Telephony.Sms._ID, id)
                put(Telephony.Sms.ADDRESS, address)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.DATE, date)
                put(Telephony.Sms.TYPE, type)
            }
        }
    }
    override fun onCreate(): Boolean = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val columns = projection ?: emptyArray()
        val cursor = MatrixCursor(columns)
        for (row in rows) cursor.addRow(columns.map { row.get(it) })
        return cursor
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri {
        val row = ContentValues(values)
        val id = rows.size + 1L
        row.put(Telephony.Sms._ID, id)
        if (overrideSubscription) row.put(Telephony.Sms.SUBSCRIPTION_ID, 7)
        row.put(Telephony.Sms.TYPE, if (uri == Telephony.Sms.Inbox.CONTENT_URI) 1 else 2)
        rows.add(row)
        if (commitThenThrow) throw IllegalStateException("synthetic post-commit failure")
        return Uri.withAppendedPath(Telephony.Sms.CONTENT_URI, id.toString())
    }
    override fun getType(uri: Uri): String? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
