package app.clearsms.data.backup

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.Telephony
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.clearsms.data.db.ClearSmsDatabase
import app.clearsms.data.db.MessageEntity
import app.clearsms.data.db.MmsStatus
import app.clearsms.domain.model.Category
import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AndroidSmsBackupReaderTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var db: ClearSmsDatabase

    @Before
    fun setUp() {
        BackupReaderProvider.rows.clear()
        Robolectric.setupContentProvider(BackupReaderProvider::class.java, "sms")
        db = Room.inMemoryDatabaseBuilder(context, ClearSmsDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        BackupReaderProvider.rows.clear()
    }

    private fun addProviderSms(
        id: Long,
        address: String,
        body: String,
        date: Long,
        type: Int,
        read: Int = 1,
        subId: Int = -1,
        dateSent: Long = 0L,
    ) {
        BackupReaderProvider.rows.add(
            ContentValues().apply {
                put(Telephony.Sms._ID, id)
                put(Telephony.Sms.ADDRESS, address)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.DATE, date)
                put(Telephony.Sms.TYPE, type)
                put(Telephony.Sms.READ, read)
                put(Telephony.Sms.SUBSCRIPTION_ID, subId)
                put(Telephony.Sms.DATE_SENT, dateSent)
                put(Telephony.Sms.THREAD_ID, 10L)
            },
        )
    }

    @Test
    fun androidFirstExportIncludesMissingProviderSmsEnrichesMatchesAndExcludesRoomOnlyRows() = runBlocking {
        // Provider SMS 1: matched in Room with finance enrichment.
        addProviderSms(1, "HDFC", "Debited 500", 1_000L, Telephony.Sms.MESSAGE_TYPE_INBOX, read = 0, subId = 2, dateSent = 900L)
        val matchedId = db.messageDao().insert(
            MessageEntity(
                id = 0, threadId = 1, sender = "HDFC", normalizedSender = "HDFC",
                body = "Debited 500", timestamp = 1_000L, isRead = true, isArchived = true,
                category = Category.IMPORTANT, systemSmsId = 1L,
            ),
        )
        // Provider SMS 2: missing from PostBox Room completely.
        addProviderSms(2, "FRIEND", "Hello from Android", 2_000L, Telephony.Sms.MESSAGE_TYPE_SENT, read = 1, subId = 1)
        // Provider SMS 3: deleted locally in PostBox -> must not be resurrected.
        addProviderSms(3, "SPAM", "Deleted msg", 3_000L, Telephony.Sms.MESSAGE_TYPE_INBOX)
        db.messageDao().insert(
            MessageEntity(
                id = 0, threadId = 2, sender = "SPAM", normalizedSender = "SPAM",
                body = "Deleted msg", timestamp = 3_000L, category = Category.PERSONAL,
                systemSmsId = 3L, deletedAt = 3_500L,
            ),
        )
        // Provider SMS 4 & 5: identical duplicates -> both exported with distinct positive IDs.
        addProviderSms(4, "OTP", "Code 1234", 4_000L, Telephony.Sms.MESSAGE_TYPE_INBOX)
        addProviderSms(5, "OTP", "Code 1234", 4_000L, Telephony.Sms.MESSAGE_TYPE_INBOX)
        db.messageDao().insert(
            MessageEntity(
                id = 0, threadId = 3, sender = "OTP", normalizedSender = "OTP",
                body = "Code 1234", timestamp = 4_000L, category = Category.OTP,
                extractedOtp = "1234", systemSmsId = 4L,
            ),
        )
        // Room-only row (no Android SMS entry, e.g., scheduled draft) -> excluded from SMS export.
        db.messageDao().insert(
            MessageEntity(
                id = 0, threadId = 4, sender = "DRAFT", normalizedSender = "DRAFT",
                body = "Scheduled draft", timestamp = 5_000L, category = Category.PERSONAL,
                systemSmsId = null,
            ),
        )

        val out = ByteArrayOutputStream()
        BackupManager(db, json, context = context).exportTo(out, preferAndroidSmsSource = true)
        val doc = json.decodeFromString(BackupDocument.serializer(), out.toString(Charsets.UTF_8.name()))

        assertThat(doc.formatVersion).isEqualTo(BackupDocument.FORMAT_VERSION)
        assertThat(doc.messages).hasSize(4)
        assertThat(doc.messages.map { it.id }.distinct()).hasSize(4)
        assertThat(doc.messages.all { it.id > 0 }).isTrue()
        assertThat(doc.messages.none { it.sender == "DRAFT" }).isTrue()
        assertThat(doc.messages.none { it.sender == "SPAM" }).isTrue()

        val bank = doc.messages.single { it.sender == "HDFC" }
        assertThat(bank.id).isEqualTo(matchedId)
        assertThat(bank.category).isEqualTo(Category.IMPORTANT.name)
        assertThat(bank.isArchived).isTrue()
        assertThat(bank.smsType).isEqualTo(1)
        assertThat(bank.sourceSubscriptionId).isEqualTo(2)
        assertThat(bank.sourceDateSent).isEqualTo(900L)
        assertThat(bank.isRead).isFalse()

        val friend = doc.messages.single { it.sender == "FRIEND" }
        assertThat(friend.smsType).isEqualTo(2)
        assertThat(friend.sourceSubscriptionId).isEqualTo(1)
        assertThat(friend.category).isEqualTo(Category.UNKNOWN.name)

        val otps = doc.messages.filter { it.sender == "OTP" }
        assertThat(otps).hasSize(2)
        assertThat(otps.count { it.extractedOtp == "1234" }).isEqualTo(1)
    }

    @Test
    fun reusedProviderIdDoesNotAttachWrongRoomEnrichment() = runBlocking {
        addProviderSms(10, "NEWBANK", "New message", 9_000L, Telephony.Sms.MESSAGE_TYPE_INBOX)
        db.messageDao().insert(
            MessageEntity(
                id = 0, threadId = 1, sender = "OLDBANK", normalizedSender = "OLDBANK",
                body = "Old message", timestamp = 1_000L, category = Category.IMPORTANT,
                extractedOtp = "9999", systemSmsId = 10L,
            ),
        )

        val out = ByteArrayOutputStream()
        BackupManager(db, json, context = context).exportTo(out, preferAndroidSmsSource = true)
        val doc = json.decodeFromString(BackupDocument.serializer(), out.toString(Charsets.UTF_8.name()))

        val exported = doc.messages.single()
        assertThat(exported.sender).isEqualTo("NEWBANK")
        assertThat(exported.body).isEqualTo("New message")
        assertThat(exported.category).isEqualTo(Category.UNKNOWN.name)
        assertThat(exported.extractedOtp).isNull()
    }

    @Test
    fun duplicateAndroidRowsDoNotReceiveAmbiguousUnlinkedRoomEnrichment() = runBlocking {
        addProviderSms(20, "OTP", "Same code", 8_000L, Telephony.Sms.MESSAGE_TYPE_INBOX)
        addProviderSms(21, "OTP", "Same code", 8_000L, Telephony.Sms.MESSAGE_TYPE_INBOX)
        // Unlinked Room row matches both Android SMS rows — must not guess which one owns it.
        db.messageDao().insert(
            MessageEntity(
                id = 0, threadId = 1, sender = "OTP", normalizedSender = "OTP",
                body = "Same code", timestamp = 8_000L, category = Category.OTP,
                extractedOtp = "4321", systemSmsId = null,
            ),
        )

        val out = ByteArrayOutputStream()
        BackupManager(db, json, context = context).exportTo(out, preferAndroidSmsSource = true)
        val doc = json.decodeFromString(BackupDocument.serializer(), out.toString(Charsets.UTF_8.name()))

        assertThat(doc.messages).hasSize(2)
        assertThat(doc.messages.all { it.extractedOtp == null }).isTrue()
        assertThat(doc.messages.all { it.category == Category.UNKNOWN.name }).isTrue()
    }

    @Test
    fun incompleteProviderRowFailsClosedInsteadOfSilentlySkipping() {
        BackupReaderProvider.rows.add(
            ContentValues().apply {
                put(Telephony.Sms._ID, 30L)
                putNull(Telephony.Sms.ADDRESS)
                put(Telephony.Sms.BODY, "incomplete")
                put(Telephony.Sms.DATE, 9_000L)
                put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
            },
        )

        assertThrows(java.io.IOException::class.java) {
            runBlocking {
                BackupManager(db, json, context = context)
                    .exportTo(ByteArrayOutputStream(), preferAndroidSmsSource = true)
            }
        }
    }

    @Test
    fun deletedAndMmsUnlinkedRowsDoNotEnrichOrOmitAndroidSms() = runBlocking {
        addProviderSms(40, "BANK", "Alert 1", 10_000L, Telephony.Sms.MESSAGE_TYPE_INBOX, read = 1)
        addProviderSms(41, "BANK", "Alert 2", 11_000L, Telephony.Sms.MESSAGE_TYPE_INBOX, read = 0)
        // Unlinked deleted Room row matching SMS 40 must neither enrich nor omit it.
        db.messageDao().insert(
            MessageEntity(
                id = 0, threadId = 1, sender = "BANK", normalizedSender = "BANK",
                body = "Alert 1", timestamp = 10_000L, category = Category.IMPORTANT,
                extractedOtp = "9999", systemSmsId = null, deletedAt = 10_500L,
            ),
        )
        // Unlinked MMS Room row matching SMS 41 must not enrich it.
        db.messageDao().insert(
            MessageEntity(
                id = 0, threadId = 1, sender = "BANK", normalizedSender = "BANK",
                body = "Alert 2", timestamp = 11_000L, category = Category.PROMOTIONAL,
                systemSmsId = null, systemMmsId = 77L, mmsStatus = MmsStatus.DOWNLOADED,
            ),
        )

        val out = ByteArrayOutputStream()
        BackupManager(db, json, context = context).exportTo(out, preferAndroidSmsSource = true)
        val doc = json.decodeFromString(BackupDocument.serializer(), out.toString(Charsets.UTF_8.name()))

        assertThat(doc.messages).hasSize(2)
        val first = doc.messages.single { it.body == "Alert 1" }
        val second = doc.messages.single { it.body == "Alert 2" }
        assertThat(first.category).isEqualTo(Category.UNKNOWN.name)
        assertThat(first.extractedOtp).isNull()
        assertThat(first.isRead).isTrue()
        assertThat(second.category).isEqualTo(Category.UNKNOWN.name)
        assertThat(second.isRead).isFalse()
    }

    @Test
    fun optionalColumnFallbackPreservesReadStatus() = runBlocking {
        BackupReaderProvider.rejectOptionalColumns = true
        try {
            addProviderSms(50, "ALICE", "Already read", 12_000L, Telephony.Sms.MESSAGE_TYPE_INBOX, read = 1)
            addProviderSms(51, "ALICE", "Still unread", 13_000L, Telephony.Sms.MESSAGE_TYPE_INBOX, read = 0)

            val out = ByteArrayOutputStream()
            BackupManager(db, json, context = context).exportTo(out, preferAndroidSmsSource = true)
            val doc = json.decodeFromString(BackupDocument.serializer(), out.toString(Charsets.UTF_8.name()))

            assertThat(doc.messages).hasSize(2)
            assertThat(doc.messages.single { it.body == "Already read" }.isRead).isTrue()
            assertThat(doc.messages.single { it.body == "Still unread" }.isRead).isFalse()
        } finally {
            BackupReaderProvider.rejectOptionalColumns = false
        }
    }

    @Test
    fun nullReadColumnValueFailsClosedInsteadOfBecomingUnread() {
        BackupReaderProvider.rows.add(
            ContentValues().apply {
                put(Telephony.Sms._ID, 60L)
                put(Telephony.Sms.ADDRESS, "ALICE")
                put(Telephony.Sms.BODY, "Missing read status")
                put(Telephony.Sms.DATE, 14_000L)
                put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
                putNull(Telephony.Sms.READ)
            },
        )

        assertThrows(java.io.IOException::class.java) {
            runBlocking {
                BackupManager(db, json, context = context)
                    .exportTo(ByteArrayOutputStream(), preferAndroidSmsSource = true)
            }
        }
    }
}

class BackupReaderProvider : ContentProvider() {
    companion object {
        val rows = mutableListOf<ContentValues>()
        var rejectOptionalColumns = false
    }
    override fun onCreate(): Boolean = true
    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val columns = projection ?: emptyArray()
        if (rejectOptionalColumns && columns.any {
                it == Telephony.Sms.SUBSCRIPTION_ID || it == Telephony.Sms.DATE_SENT || it == Telephony.Sms.THREAD_ID
            }
        ) {
            throw IllegalArgumentException("Optional column not supported")
        }
        val afterId = selectionArgs?.firstOrNull()?.toLongOrNull() ?: 0L
        val cursor = MatrixCursor(columns)
        rows.filter { (it.getAsLong(Telephony.Sms._ID) ?: 0L) > afterId }
            .sortedBy { it.getAsLong(Telephony.Sms._ID) ?: 0L }
            .forEach { row -> cursor.addRow(columns.map { row.get(it) }) }
        return cursor
    }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
