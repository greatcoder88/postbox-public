package app.clearsms.data.backup

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

/**
 * Durable write-ahead bookkeeping for Android SMS provider inserts.
 *
 * This stores only work/row ids and states, never SMS content, sender or SIM
 * identity. A PENDING row after interruption is intentionally ambiguous: a
 * provider may have committed before the process died. Callers must not
 * blindly retry it. Not yet connected to the restore worker.
 */
internal class SmsRestoreJournal(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "sms-restore-journal.db", null, 1) {

    internal enum class Phase { PENDING, APPLIED, LINKED }
    internal data class Entry(val phase: Phase, val providerId: Long?)
    internal data class Record(val backupId: Long, val phase: Phase, val providerId: Long?)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE restore_items (" +
                "work_id TEXT NOT NULL, backup_id INTEGER NOT NULL, " +
                "phase TEXT NOT NULL, provider_id INTEGER, " +
                "PRIMARY KEY(work_id, backup_id))",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Never erase an in-flight recovery journal as an upgrade fallback.
        throw IllegalStateException("Unsupported SMS restore journal version")
    }

    /** Persist intent before a single provider insert; false means it already exists. */
    internal fun begin(work: UUID, backupId: Long): Boolean {
        require(backupId > 0) { "Invalid backup row id" }
        val values = ContentValues().apply {
            put("work_id", work.toString())
            put("backup_id", backupId)
            put("phase", Phase.PENDING.name)
        }
        return writableDatabase.insertWithOnConflict(
            "restore_items", null, values, SQLiteDatabase.CONFLICT_IGNORE,
        ) != -1L
    }

    /** Persist the provider's returned ID before linking the Room record. */
    internal fun markApplied(work: UUID, backupId: Long, providerId: Long) {
        require(providerId > 0) { "Invalid provider row id" }
        val values = ContentValues().apply {
            put("phase", Phase.APPLIED.name)
            put("provider_id", providerId)
        }
        val changed = writableDatabase.update(
            "restore_items", values, "work_id = ? AND backup_id = ? AND phase = ?",
            arrayOf(work.toString(), backupId.toString(), Phase.PENDING.name),
        )
        check(changed == 1) { "SMS restore journal state conflict" }
    }

    /** Call only after the Room row and its relationships are durably committed. */
    internal fun markLinked(work: UUID, backupId: Long) {
        val values = ContentValues().apply { put("phase", Phase.LINKED.name) }
        val changed = writableDatabase.update(
            "restore_items", values, "work_id = ? AND backup_id = ? AND phase = ? AND provider_id IS NOT NULL",
            arrayOf(work.toString(), backupId.toString(), Phase.APPLIED.name),
        )
        check(changed == 1) { "SMS restore journal state conflict" }
    }

    internal fun entry(work: UUID, backupId: Long): Entry? =
        readableDatabase.query(
            "restore_items", arrayOf("phase", "provider_id"),
            "work_id = ? AND backup_id = ?", arrayOf(work.toString(), backupId.toString()),
            null, null, null,
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val phase = Phase.valueOf(cursor.getString(0))
            val providerId = if (cursor.isNull(1)) null else cursor.getLong(1)
            check((phase == Phase.PENDING) == (providerId == null)) { "Invalid SMS restore journal state" }
            Entry(phase, providerId)
        }

    /**
     * Lists every journaled row for [work] without reading any SMS content.
     * Callers use this to report partial or interrupted restores for review.
     */
    internal fun entriesForWork(work: UUID): List<Record> =
        readableDatabase.query(
            "restore_items", arrayOf("backup_id", "phase", "provider_id"),
            "work_id = ?", arrayOf(work.toString()),
            null, null, "backup_id ASC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val backupId = cursor.getLong(0)
                    val phase = Phase.valueOf(cursor.getString(1))
                    val providerId = if (cursor.isNull(2)) null else cursor.getLong(2)
                    check((phase == Phase.PENDING) == (providerId == null)) { "Invalid SMS restore journal state" }
                    add(Record(backupId, phase, providerId))
                }
            }
        }

    /** Returns counts per phase for [work]; empty when nothing has been journaled. */
    internal fun countsByPhase(work: UUID): Map<Phase, Int> {
        val counts = mutableMapOf<Phase, Int>()
        readableDatabase.rawQuery(
            "SELECT phase, COUNT(*) FROM restore_items WHERE work_id = ? GROUP BY phase",
            arrayOf(work.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                counts[Phase.valueOf(cursor.getString(0))] = cursor.getInt(1)
            }
        }
        return counts
    }

    /** True when any row in [work] is still PENDING or APPLIED (not yet LINKED). */
    internal fun hasUnfinishedWork(work: UUID): Boolean =
        readableDatabase.rawQuery(
            "SELECT 1 FROM restore_items WHERE work_id = ? AND phase != ? LIMIT 1",
            arrayOf(work.toString(), Phase.LINKED.name),
        ).use { cursor -> cursor.moveToFirst() }
}
