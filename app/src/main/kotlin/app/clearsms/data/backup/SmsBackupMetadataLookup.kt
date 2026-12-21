package app.clearsms.data.backup

import android.content.Context
import android.database.Cursor
import android.provider.Telephony
import app.clearsms.data.db.DeliveryStatus
import app.clearsms.data.db.MessageEntity

/**
 * Reads optional metadata from Android's current SMS store for a backup.
 *
 * Provider ids can be reused and restored Room ids are device-local, so a row
 * is matched by its exact address, body and timestamp instead. Conflicting
 * provider candidates remain unknown. No message content is logged.
 */
internal class SmsBackupMetadataLookup(private val context: Context) {
    internal data class Key(val address: String, val body: String, val date: Long)
    internal data class Metadata(val type: Int, val subscriptionId: Int?, val dateSent: Long?)
    internal fun lookup(messages: List<MessageEntity>): Map<Long, Metadata> {
        val eligible = messages.filter {
            it.systemMmsId == null && it.mmsStatus == null &&
                it.mmsRecipients == null && it.attachmentKinds == null &&
                it.deliveryStatus != DeliveryStatus.SCHEDULED
        }
        if (eligible.isEmpty()) return emptyMap()
        val keys = eligible.map { Key(it.sender, it.body, it.timestamp) }.toHashSet()
        val dates = eligible.map { it.timestamp }.distinct()
        val output = mutableMapOf<Key, MutableSet<Metadata>>()
        for (batch in dates.chunked(400)) {
            val placeholders = batch.joinToString(",") { "?" }
            val selection = "${Telephony.Sms.DATE} IN ($placeholders)"
            val args = batch.map { it.toString() }.toTypedArray()
            val cursor = query(selection, args, true) ?: query(selection, args, false) ?: continue
            cursor.use {
                val address = it.getColumnIndex(Telephony.Sms.ADDRESS)
                val body = it.getColumnIndex(Telephony.Sms.BODY)
                val date = it.getColumnIndex(Telephony.Sms.DATE)
                val type = it.getColumnIndex(Telephony.Sms.TYPE)
                val sim = it.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)
                val sent = it.getColumnIndex(Telephony.Sms.DATE_SENT)
                if (address < 0 || body < 0 || date < 0 || type < 0) return@use
                while (it.moveToNext()) {
                    if (it.isNull(address) || it.isNull(body) || it.isNull(date) || it.isNull(type)) continue
                    val kind = it.getInt(type)
                    if (kind != Telephony.Sms.MESSAGE_TYPE_INBOX && kind != Telephony.Sms.MESSAGE_TYPE_SENT) continue
                    val key = Key(it.getString(address), it.getString(body), it.getLong(date))
                    if (key !in keys) continue
                    val subscription = if (sim >= 0 && !it.isNull(sim)) it.getInt(sim).takeIf { id -> id >= 0 } else null
                    val dateSent = if (sent >= 0 && !it.isNull(sent)) it.getLong(sent).takeIf { d -> d > 0 } else null
                    output.getOrPut(key) { mutableSetOf() }.add(Metadata(kind, subscription, dateSent))
                }
            }
        }
        return eligible.mapNotNull { message ->
            val key = Key(message.sender, message.body, message.timestamp)
            output[key]?.singleOrNull()?.let { message.id to it }
        }.toMap()
    }

    private fun query(selection: String, args: Array<String>, extra: Boolean): Cursor? {
        val columns = mutableListOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE)
        if (extra) columns.addAll(listOf(Telephony.Sms.SUBSCRIPTION_ID, Telephony.Sms.DATE_SENT))
        return try {
            context.contentResolver.query(Telephony.Sms.CONTENT_URI, columns.toTypedArray(), selection, args, null)
        } catch (_: Exception) {
            null
        }
    }
}
