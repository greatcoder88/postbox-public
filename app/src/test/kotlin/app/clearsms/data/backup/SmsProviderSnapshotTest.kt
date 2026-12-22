package app.clearsms.data.backup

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
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SmsProviderSnapshotTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val key = SmsRestorePlanner.Key("A", "synthetic", 1000L)

    @Before
    fun setUp() {
        SnapshotProvider.mode = "normal"
        Robolectric.setupContentProvider(SnapshotProvider::class.java, "sms")
    }

    @Test
    fun readsMatchingBodyAndTimeIncludingOtherAddresses() {
        val rows = SmsProviderSnapshot(context).read(listOf(key))
        assertThat(rows).containsExactly(
            SmsRestorePlanner.ProviderRow(1, key, 1, 7, 11),
            SmsRestorePlanner.ProviderRow(2, key.copy(address = "B"), 2),
        )
    }

    @Test
    fun missingOrDeniedProviderIsNotAnEmptyInbox() {
        SnapshotProvider.mode = "null"
        assertThrows(IOException::class.java) { SmsProviderSnapshot(context).read(listOf(key)) }
        SnapshotProvider.mode = "denied"
        assertThrows(IOException::class.java) { SmsProviderSnapshot(context).read(listOf(key)) }
    }

    @Test
    fun emptyBaselineRequiresSuccessfulCompleteQuery() {
        SnapshotProvider.mode = "empty"
        assertThat(SmsProviderSnapshot(context).visibleStoreIsEmpty()).isTrue()
        SnapshotProvider.mode = "normal"
        assertThat(SmsProviderSnapshot(context).visibleStoreIsEmpty()).isFalse()
        SnapshotProvider.mode = "null"
        assertThrows(IOException::class.java) { SmsProviderSnapshot(context).visibleStoreIsEmpty() }
        SnapshotProvider.mode = "denied"
        assertThrows(IOException::class.java) { SmsProviderSnapshot(context).visibleStoreIsEmpty() }
        SnapshotProvider.mode = "noId"
        assertThrows(IOException::class.java) { SmsProviderSnapshot(context).visibleStoreIsEmpty() }
    }

    @Test
    fun missingRequiredColumnIsNotAnEmptyInbox() {
        SnapshotProvider.mode = "missingColumn"
        assertThrows(IOException::class.java) { SmsProviderSnapshot(context).read(listOf(key)) }
    }
}

class SnapshotProvider : ContentProvider() {
    companion object { var mode = "normal" }
    override fun onCreate(): Boolean = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        if (mode == "denied") throw SecurityException("synthetic")
        if (mode == "null") return null
        if (mode == "noId") return MatrixCursor(arrayOf("other"))
        val columns = if (mode == "missingColumn") arrayOf(Telephony.Sms._ID) else projection ?: emptyArray()
        val cursor = MatrixCursor(columns)
        if (mode != "missingColumn" && mode != "empty") {
            fun add(id: Int, address: String, body: String, type: Int, sim: Int?, thread: Int?) {
                cursor.addRow(columns.map<String, Any?> { col ->
                    when (col) {
                        Telephony.Sms._ID -> id
                        Telephony.Sms.ADDRESS -> address
                        Telephony.Sms.BODY -> body
                        Telephony.Sms.DATE -> 1000L
                        Telephony.Sms.TYPE -> type
                        Telephony.Sms.SUBSCRIPTION_ID -> sim
                        Telephony.Sms.THREAD_ID -> thread
                        else -> null
                    }
                })
            }
            add(1, "A", "synthetic", 1, 7, 11)
            add(2, "B", "synthetic", 2, null, null)
            add(3, "A", "different", 1, null, null)
        }
        return cursor
    }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
