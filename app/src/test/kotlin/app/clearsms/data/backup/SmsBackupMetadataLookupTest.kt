package app.clearsms.data.backup

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.Telephony
import androidx.test.core.app.ApplicationProvider
import app.clearsms.data.db.MessageEntity
import app.clearsms.domain.model.Category
import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SmsBackupMetadataLookupTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val message = MessageEntity(
        id = 1, threadId = 1, sender = "TEST", normalizedSender = "TEST",
        body = "synthetic message", timestamp = 1000, category = Category.PERSONAL,
    )

    @Before
    fun setUp() {
        MetadataSmsProvider.rows.clear()
        Robolectric.setupContentProvider(MetadataSmsProvider::class.java, "sms")
    }

    @Test
    fun findsAuthoritativeDirectionAndSubscriptionByExactMessage() {
        MetadataSmsProvider.rows += MetadataSmsProvider.Row("TEST", "synthetic message", 1000, 2, 7, 900)
        val metadata = SmsBackupMetadataLookup(context).lookup(listOf(message))[1]
        assertThat(metadata?.type).isEqualTo(2)
        assertThat(metadata?.subscriptionId).isEqualTo(7)
        assertThat(metadata?.dateSent).isEqualTo(900)
        assertThat(message.toBackup(metadata).smsType).isEqualTo(2)
        assertThat(message.toBackup(metadata).toEntity(RestoreIssues()).isOutgoing).isTrue()
    }

    @Test
    fun conflictingDirectionsAreUnknown() {
        MetadataSmsProvider.rows += MetadataSmsProvider.Row("TEST", "synthetic message", 1000, 1, 3, 0)
        MetadataSmsProvider.rows += MetadataSmsProvider.Row("TEST", "synthetic message", 1000, 2, 7, 0)
        assertThat(SmsBackupMetadataLookup(context).lookup(listOf(message))).isEmpty()
        assertThat(message.toBackup().smsType).isNull()
    }

    @Test
    fun unrelatedBodyAndUnknownSimAreNotGuessed() {
        MetadataSmsProvider.rows += MetadataSmsProvider.Row("TEST", "different text", 1000, 2, 3, 0)
        assertThat(SmsBackupMetadataLookup(context).lookup(listOf(message))).isEmpty()
        MetadataSmsProvider.rows += MetadataSmsProvider.Row("TEST", "synthetic message", 1000, 1, -1, 0)
        val found = SmsBackupMetadataLookup(context).lookup(listOf(message))[1]
        assertThat(found?.type).isEqualTo(1)
        assertThat(found?.subscriptionId).isNull()
        assertThat(found?.dateSent).isNull()
    }

    @Test
    fun appHintsAreRetainedButNotTreatedAsProviderVerified() {
        val backup = message.copy(isOutgoing = true, subscriptionId = 7).toBackup()
        assertThat(backup.smsType).isNull()
        assertThat(backup.sourceSubscriptionId).isNull()
        assertThat(backup.appOutgoingHint).isTrue()
        assertThat(backup.appSubscriptionIdHint).isEqualTo(7)
    }

    @Test
    fun legacyBackupDirectionAndSimRemainUnknown() {
        val input = """{"formatVersion":1,"createdAt":1,
            "messages":[{"id":1,"threadId":1,"sender":"TEST","normalizedSender":"TEST",
            "body":"hello","timestamp":1,"isRead":true,"isArchived":false,"category":"PERSONAL"}]}"""
        val message = Json.decodeFromString(BackupDocument.serializer(), input).messages.single()
        assertThat(message.smsType).isNull()
        assertThat(message.sourceSubscriptionId).isNull()
        assertThat(message.appOutgoingHint).isNull()
        assertThat(message.appSubscriptionIdHint).isNull()
    }

    @Test
    fun mmsIsNotClassifiedAsSmsEvenWhenContentsMatch() {
        MetadataSmsProvider.rows += MetadataSmsProvider.Row("TEST", "synthetic message", 1000, 1, 3, 0)
        assertThat(SmsBackupMetadataLookup(context).lookup(listOf(message.copy(systemMmsId = 4)))).isEmpty()
    }
}

class MetadataSmsProvider : ContentProvider() {
    data class Row(val address: String, val body: String, val date: Long, val type: Int, val sim: Int, val sent: Long)
    companion object { val rows = mutableListOf<Row>() }
    override fun onCreate(): Boolean = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val cols = projection ?: emptyArray()
        val cursor = MatrixCursor(cols)
        for (row in rows) {
            cursor.addRow(cols.map { col ->
                when (col) {
                    Telephony.Sms.ADDRESS -> row.address
                    Telephony.Sms.BODY -> row.body
                    Telephony.Sms.DATE -> row.date
                    Telephony.Sms.TYPE -> row.type
                    Telephony.Sms.SUBSCRIPTION_ID -> row.sim
                    Telephony.Sms.DATE_SENT -> row.sent
                    else -> null
                }
            })
        }
        return cursor
    }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
