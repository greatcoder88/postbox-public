package app.clearsms.data.backup

import android.content.Context
import android.provider.Telephony
import java.io.IOException

/**
 * Streams eligible sent/received SMS directly from Android's SMS store in
 * ascending `_id` pages so Android is the source of truth for backups.
 *
 * Fails closed on provider errors, null cursors, or missing required columns.
 * Never logs SMS content or phone numbers.
 */
internal class AndroidSmsBackupReader(private val context: Context) {
    internal data class ProviderSms(
        val id: Long,
        val address: String,
        val body: String,
        val date: Long,
        val type: Int,
        val read: Boolean,
        val subscriptionId: Int?,
        val dateSent: Long?,
        val threadId: Long?,
    )

    /** Counts eligible sent/received SMS rows for backup progress reporting. */
    internal fun countEligible(): Int {
        val selection = "${Telephony.Sms.TYPE} IN (?, ?)"
        val args = arrayOf(
            Telephony.Sms.MESSAGE_TYPE_INBOX.toString(),
            Telephony.Sms.MESSAGE_TYPE_SENT.toString(),
        )
        val cursor = try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms._ID),
                selection,
                args,
                null,
            )
        } catch (_: Exception) {
            return 0
        } ?: return 0
        return try {
            cursor.use { it.count }
        } catch (_: Exception) {
            0
        }
    }

    internal suspend fun forEachPage(
        pageSize: Int = DEFAULT_PAGE_SIZE,
        block: suspend (List<ProviderSms>) -> Unit,
    ) {
        require(pageSize > 0) { "pageSize must be positive" }
        var afterId = 0L
        val required = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
        )
        val extended = required + arrayOf(
            Telephony.Sms.READ,
            Telephony.Sms.SUBSCRIPTION_ID,
            Telephony.Sms.DATE_SENT,
            Telephony.Sms.THREAD_ID,
        )
        while (true) {
            val selection = "${Telephony.Sms._ID} > ? AND ${Telephony.Sms.TYPE} IN (?, ?)"
            val args = arrayOf(
                afterId.toString(),
                Telephony.Sms.MESSAGE_TYPE_INBOX.toString(),
                Telephony.Sms.MESSAGE_TYPE_SENT.toString(),
            )
            val sortOrder = "${Telephony.Sms._ID} ASC LIMIT $pageSize"
            val cursor = try {
                context.contentResolver.query(Telephony.Sms.CONTENT_URI, extended, selection, args, sortOrder)
            } catch (_: IllegalArgumentException) {
                // Retry read-only with required columns if an OEM omits optional columns.
                null
            } catch (e: Exception) {
                throw IOException("Could not read the Android SMS store for backup", e)
            } ?: try {
                context.contentResolver.query(Telephony.Sms.CONTENT_URI, required, selection, args, sortOrder)
            } catch (e: Exception) {
                throw IOException("Could not read the Android SMS store for backup", e)
            } ?: throw IOException("Android SMS store is unavailable")

            val page = try {
                cursor.use {
                    val idIdx = it.getColumnIndexOrThrow(Telephony.Sms._ID)
                    val addrIdx = it.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                    val bodyIdx = it.getColumnIndexOrThrow(Telephony.Sms.BODY)
                    val dateIdx = it.getColumnIndexOrThrow(Telephony.Sms.DATE)
                    val typeIdx = it.getColumnIndexOrThrow(Telephony.Sms.TYPE)
                    val readIdx = it.getColumnIndex(Telephony.Sms.READ)
                    val subIdx = it.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)
                    val sentIdx = it.getColumnIndex(Telephony.Sms.DATE_SENT)
                    val threadIdx = it.getColumnIndex(Telephony.Sms.THREAD_ID)
                    buildList<ProviderSms> {
                        while (it.moveToNext()) {
                            if (it.isNull(idIdx) || it.isNull(addrIdx) || it.isNull(bodyIdx) ||
                                it.isNull(dateIdx) || it.isNull(typeIdx)) {
                                continue
                            }
                            val id = it.getLong(idIdx)
                            if (id <= 0L) continue
                            val type = it.getInt(typeIdx)
                            if (type != Telephony.Sms.MESSAGE_TYPE_INBOX && type != Telephony.Sms.MESSAGE_TYPE_SENT) {
                                continue
                            }
                            val read = readIdx >= 0 && !it.isNull(readIdx) && it.getInt(readIdx) == 1
                            val sub: Int? = if (subIdx >= 0 && !it.isNull(subIdx)) {
                                it.getInt(subIdx).takeIf { v -> v >= 0 }
                            } else {
                                null
                            }
                            val dateSent: Long? = if (sentIdx >= 0 && !it.isNull(sentIdx)) {
                                it.getLong(sentIdx).takeIf { v -> v > 0L }
                            } else {
                                null
                            }
                            val threadId: Long? = if (threadIdx >= 0 && !it.isNull(threadIdx)) {
                                it.getLong(threadIdx).takeIf { v -> v > 0L }
                            } else {
                                null
                            }
                            add(
                                ProviderSms(
                                    id = id,
                                    address = it.getString(addrIdx),
                                    body = it.getString(bodyIdx),
                                    date = it.getLong(dateIdx),
                                    type = type,
                                    read = read,
                                    subscriptionId = sub,
                                    dateSent = dateSent,
                                    threadId = threadId,
                                ),
                            )
                        }
                    }
                }
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException("Could not read the Android SMS store for backup", e)
            }
            if (page.isEmpty()) break
            block(page)
            if (page.size < pageSize) break
            afterId = page.last().id
        }
    }

    private companion object {
        const val DEFAULT_PAGE_SIZE = 500
    }
}
