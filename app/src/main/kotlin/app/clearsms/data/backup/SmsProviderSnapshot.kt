package app.clearsms.data.backup

import android.content.Context
import android.provider.Telephony
import java.io.IOException

/**
 * Read-only snapshot for conservative SMS matching. Never treat provider
 * failures or missing columns as an empty inbox.
 *
 * This component is not yet wired to restore. SMS content is sensitive and
 * must not be logged or included in exception messages.
 */
internal class SmsProviderSnapshot(private val context: Context) {
    /**
     * Check the whole provider visible to this app, not merely backup matches.
     * Null cursors, missing columns and query failures never mean empty.
     * This snapshot does not prevent another client from writing afterwards.
     */
    internal fun visibleStoreIsEmpty(): Boolean {
        val cursor = try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID), null, null, null,
            )
        } catch (e: Exception) {
            throw IOException("Could not inspect the Android SMS store", e)
        } ?: throw IOException("Android SMS store is unavailable")
        try {
            cursor.use {
                it.getColumnIndexOrThrow(Telephony.Sms._ID)
                return !it.moveToFirst()
            }
        } catch (e: Exception) {
            throw IOException("Could not inspect the Android SMS store", e)
        }
    }

    internal fun read(keys: Collection<SmsRestorePlanner.Key>): List<SmsRestorePlanner.ProviderRow> {
        if (keys.isEmpty()) return emptyList()
        val timestamps = keys.map { it.date }.distinct()
        val possible = keys.map { it.body to it.date }.toHashSet()
        val result = mutableListOf<SmsRestorePlanner.ProviderRow>()
        for (batch in timestamps.chunked(400)) {
            val selection = "${Telephony.Sms.DATE} IN (" + batch.joinToString(",") { "?" } + ")"
            val projection = arrayOf(
                Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
                Telephony.Sms.DATE, Telephony.Sms.TYPE,
            )
            val args = batch.map { it.toString() }.toTypedArray()
            val extended = projection + arrayOf(Telephony.Sms.SUBSCRIPTION_ID, Telephony.Sms.THREAD_ID)
            val cursor = try {
                context.contentResolver.query(Telephony.Sms.CONTENT_URI, extended, selection, args, null)
            } catch (_: IllegalArgumentException) {
                // Some providers omit optional columns. Retry read-only with
                // required columns; unknown SIM/thread remain null.
                null
            } catch (e: Exception) {
                throw IOException("Could not read the Android SMS store", e)
            } ?: try {
                context.contentResolver.query(Telephony.Sms.CONTENT_URI, projection, selection, args, null)
            } catch (e: Exception) {
                throw IOException("Could not read the Android SMS store", e)
            } ?: throw IOException("Android SMS store is unavailable")
            try {
                cursor.use {
                    val id = it.getColumnIndexOrThrow(Telephony.Sms._ID)
                    val address = it.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                    val body = it.getColumnIndexOrThrow(Telephony.Sms.BODY)
                    val date = it.getColumnIndexOrThrow(Telephony.Sms.DATE)
                    val type = it.getColumnIndexOrThrow(Telephony.Sms.TYPE)
                    val sim = it.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)
                    val thread = it.getColumnIndex(Telephony.Sms.THREAD_ID)
                    while (it.moveToNext()) {
                        if (it.isNull(id) || it.isNull(address) || it.isNull(body) ||
                            it.isNull(date) || it.isNull(type)) {
                            // An incomplete provider row may be a possible match.
                            // Do not treat the corresponding inbox as empty.
                            throw IOException("Android SMS store returned incomplete data")
                        }
                        val rowBody = it.getString(body)
                        val rowDate = it.getLong(date)
                        if ((rowBody to rowDate) !in possible) continue
                        val rowId = it.getLong(id)
                        if (rowId <= 0) throw IOException("Android SMS store returned an invalid row")
                        result.add(
                            SmsRestorePlanner.ProviderRow(
                                rowId,
                                SmsRestorePlanner.Key(it.getString(address), rowBody, rowDate),
                                it.getInt(type),
                                if (sim >= 0 && !it.isNull(sim)) it.getInt(sim).takeIf { value -> value >= 0 } else null,
                                if (thread >= 0 && !it.isNull(thread)) it.getLong(thread).takeIf { value -> value > 0L } else null,
                            ),
                        )
                    }
                }
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException("Could not read the Android SMS store", e)
            }
        }
        return result
    }
}
