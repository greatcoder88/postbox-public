package app.clearsms.data.backup

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Cooperative in-process coordination between an active SMS restore and
 * [app.clearsms.sms.SystemSmsImporter].
 *
 * Importantly, [app.clearsms.receiver.SmsReceiver] is **never** paused here:
 * newly arriving SMS must continue to be persisted live without being dropped.
 * Instead, bulk import yields while a restore is running so `persistImportedPage`
 * cannot race with restore or delete freshly restored blocked-sender rows from
 * Android's SMS provider.
 */
internal object SmsRestoreCoordinator {
    private val activeRestores = AtomicInteger(0)
    private val gate = Mutex()

    /** True while an SMS restore session is actively running. */
    fun isRestoreActive(): Boolean = activeRestores.get() > 0

    /**
     * Runs a restore block exclusively against bulk-import page commits.
     * Multiple restores serialize behind [gate].
     */
    suspend fun <T> withRestore(block: suspend () -> T): T {
        activeRestores.incrementAndGet()
        try {
            return gate.withLock { block() }
        } finally {
            activeRestores.decrementAndGet()
        }
    }

    /**
     * Attempts to run one bulk-import page commit without racing a restore.
     * Returns `null` if a restore is currently active or holds [gate], so the
     * importer leaves its checkpoint untouched and catches up on a later run.
     */
    suspend fun <T> tryWithImportPage(block: suspend () -> T): T? {
        if (isRestoreActive() || !gate.tryLock()) return null
        try {
            if (isRestoreActive()) return null
            return block()
        } finally {
            gate.unlock()
        }
    }
}
