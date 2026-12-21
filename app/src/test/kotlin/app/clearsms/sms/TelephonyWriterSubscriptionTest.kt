package app.clearsms.sms

import android.app.role.RoleManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.Telephony
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TelephonyWriterSubscriptionTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        CaptureSmsProvider.lastValues = null
        CaptureSmsProvider.lastUri = null
        Robolectric.setupContentProvider(CaptureSmsProvider::class.java, "sms")
        val roles = context.getSystemService(RoleManager::class.java)
        shadowOf(roles).addHeldRole(RoleManager.ROLE_SMS)
    }

    @Test
    fun incomingUsesInboxAndPreservesKnownSubscription() {
        val result = TelephonyWriter(context).writeInbox("SENDER", "hello", 123L, null, 7)
        assertThat(result).isNotNull()
        assertThat(CaptureSmsProvider.lastUri).isEqualTo(Telephony.Sms.Inbox.CONTENT_URI)
        assertThat(CaptureSmsProvider.lastValues?.getAsInteger(Telephony.Sms.SUBSCRIPTION_ID)).isEqualTo(7)
    }

    @Test
    fun sentUsesSentBoxAndPreservesKnownSubscription() {
        val result = TelephonyWriter(context).writeSent("+15550000000", "hello", 123L, 3)
        assertThat(result).isNotNull()
        assertThat(CaptureSmsProvider.lastUri).isEqualTo(Telephony.Sms.Sent.CONTENT_URI)
        assertThat(CaptureSmsProvider.lastValues?.getAsInteger(Telephony.Sms.SUBSCRIPTION_ID)).isEqualTo(3)
    }

    @Test
    fun missingOrInvalidSubscriptionIsNotInvented() {
        val writer = TelephonyWriter(context)
        assertThat(writer.writeInbox("SENDER", "hello", 123L, null, null)).isNotNull()
        assertThat(CaptureSmsProvider.lastValues?.containsKey(Telephony.Sms.SUBSCRIPTION_ID)).isFalse()
        assertThat(writer.writeSent("+15550000000", "hello", 123L, -1)).isNotNull()
        assertThat(CaptureSmsProvider.lastValues?.containsKey(Telephony.Sms.SUBSCRIPTION_ID)).isFalse()
    }
}

class CaptureSmsProvider : ContentProvider() {
    companion object {
        var lastValues: ContentValues? = null
        var lastUri: Uri? = null
    }

    override fun onCreate(): Boolean = true
    override fun insert(uri: Uri, values: ContentValues?): Uri {
        lastUri = uri
        lastValues = values?.let { ContentValues(it) }
        return Uri.withAppendedPath(uri, "123")
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
