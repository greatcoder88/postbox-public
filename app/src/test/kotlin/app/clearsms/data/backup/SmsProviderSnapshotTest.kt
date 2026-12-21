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
            SmsRestorePlanner.ProviderRow(1, key, 1),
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
        val columns = if (mode == "missingColumn") arrayOf(Telephony.Sms._ID) else projection ?: emptyArray()
        val cursor = MatrixCursor(columns)
        if (mode != "missingColumn") {
            cursor.addRow(arrayOf(1, "A", "synthetic", 1000L, 1))
            cursor.addRow(arrayOf(2, "B", "synthetic", 1000L, 2))
            cursor.addRow(arrayOf(3, "A", "different", 1000L, 1))
        }
        return cursor
    }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
