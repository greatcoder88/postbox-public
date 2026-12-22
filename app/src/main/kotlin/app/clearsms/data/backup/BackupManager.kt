package app.clearsms.data.backup

import android.content.Context
import androidx.room.withTransaction
import app.clearsms.data.db.ClearSmsDatabase
import app.clearsms.data.db.ThreadRekeyer
import app.clearsms.data.repository.SenderNormalizer
import app.clearsms.data.rules.RuleSources
import app.clearsms.data.rules.RulesRevision
import app.clearsms.diagnostics.Diag
import app.clearsms.diagnostics.DiagField.Companion.count
import app.clearsms.diagnostics.DiagField.Companion.flag
import app.clearsms.domain.model.Category
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.UUID

/** Live counts emitted while restoring SMS into Android's SMS store. */
data class SmsRestoreProgress(
    val processed: Int,
    val total: Int,
    val linked: Int,
    val inserted: Int,
    val deferred: Int,
)

/** Outcome of a successful restore, surfaced to the user. */
data class RestoreResult(
    val messages: Int,
    val accounts: Int,
    val transactions: Int,
    val rules: Int,
    val reminders: Int,
    /** Unknown field values replaced with safe defaults (e.g. an unknown category). */
    val defaultedValues: Int,
    /** Rows dropped because no safe default existed (e.g. an unknown transaction type). */
    val skippedRows: Int,
    /** Number of SMS newly inserted into Android's system SMS provider. */
    val providerInserted: Int = 0,
    /** Number of backup SMS deferred instead of guessed or duplicated. */
    val smsDeferred: Int = 0,
    /** Subset of deferred SMS that lacked a verified sent/received direction. */
    val unknownDirection: Int = 0,
    /** True when restore stopped early or left unfinished journal rows requiring review. */
    val needsReview: Boolean = false,
    /** Count of restored rows where the phone's SMS provider overrode -1 with a default SIM. */
    val providerAssignedSim: Int = 0,
    /** Subset of deferred SMS skipped due to duplicate/ambiguous matches. */
    val deferredDuplicate: Int = 0,
    /** Subset of deferred SMS skipped because the message was deleted locally. */
    val deferredDeleted: Int = 0,
    /** Subset of deferred SMS skipped due to MMS, invalid type, or existing-row conflict. */
    val deferredConflict: Int = 0,
    /** PostBox-only rows (e.g. scheduled drafts/MMS/legacy) linked or saved in Room only. */
    val roomOnly: Int = 0,
)

/**
 * Local backup and restore of the whole database as a single JSON document.
 *
 * Backups are plain files the user controls; nothing ever leaves the device.
 */
class BackupManager(
    private val database: ClearSmsDatabase,
    private val json: Json,
    /** Bumped after a restore replaces the user rules; see [RulesRevision]. */
    private val rulesRevision: RulesRevision = RulesRevision(),
    private val context: Context? = null,
) {
    /**
     * Serializes all tables to [output] as JSON. The stream is not closed.
     *
     * Only USER rules are exported: bundled/community rules ship with the APK
     * and re-seeding them from a backup would let a crafted file overwrite
     * them (their ids are public in the repository).
     *
     * @param otpCutoffMs when set, OTP messages older than this timestamp are
     * excluded - automatic backups pass the user's OTP auto-delete cutoff so
     * a backup can never resurrect OTPs the retention policy already deleted.
     */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun exportTo(
        output: OutputStream,
        otpCutoffMs: Long? = null,
        preferAndroidSmsSource: Boolean = false,
        onProgress: suspend (processed: Int, total: Int) -> Unit = { _, _ -> },
    ) {
        // Keep a consistent database snapshot while streaming message pages.
        // Do not close the caller's stream.
        val writer = OutputStreamWriter(output, Charsets.UTF_8).buffered()
        var messageCount = 0
        var transactionCount = 0
        var ruleCount = 0
        val appContext = if (preferAndroidSmsSource) context else null
        database.withTransaction {
            fun <T> array(name: String, values: List<T>, serializer: KSerializer<T>) {
                writer.write(",\"$name\":[")
                values.forEachIndexed { index, value ->
                    if (index != 0) writer.write(",")
                    writer.write(json.encodeToString(serializer, value))
                }
                writer.write("]")
            }
            writer.write("{\"formatVersion\":${BackupDocument.FORMAT_VERSION},\"createdAt\":${System.currentTimeMillis()},\"messages\":[")
            var first = true
            if (appContext != null) {
                // Android-first backup: read every eligible sent/received SMS
                // directly from Android's SMS store and attach PostBox metadata
                // only when verified. PostBox-only rows are excluded from SMS.
                var nextSyntheticId = (database.messageDao().pageForBackup(null, 1).firstOrNull()?.id ?: 0L)
                var scanAfter: Long? = null
                while (true) {
                    val scan = database.messageDao().pageForBackup(scanAfter, 500)
                    if (scan.isEmpty()) break
                    for (m in scan) {
                        if (m.id > nextSyntheticId) nextSyntheticId = m.id
                    }
                    scanAfter = scan.last().id
                }
                val usedRoomIds = mutableSetOf<Long>()
                val reader = AndroidSmsBackupReader(appContext)
                val totalSms = reader.countEligible()
                var scanned = 0
                if (totalSms > 0) onProgress(0, totalSms)
                reader.forEachPage { page ->
                    val linkedBySystemId = database.messageDao()
                        .bySystemSmsIds(page.map { it.id })
                        .associateBy { it.systemSmsId }
                    for (providerRow in page) {
                        scanned++
                        if (totalSms > 0 && (scanned == 1 || scanned == totalSms || scanned % 250 == 0)) {
                            onProgress(scanned, totalSms)
                        }
                        val metadata = SmsBackupMetadataLookup.Metadata(
                            type = providerRow.type,
                            subscriptionId = providerRow.subscriptionId,
                            dateSent = providerRow.dateSent,
                        )
                        // Primary match: verified systemSmsId (reused-_id guard).
                        val direct = linkedBySystemId[providerRow.id]?.takeIf {
                            it.sender == providerRow.address &&
                                it.body == providerRow.body &&
                                it.timestamp == providerRow.date &&
                                it.id !in usedRoomIds
                        }
                        // Fallback match: only when BOTH the Android SMS row
                        // AND the unlinked Room row are unique for this exact
                        // (address, body, date) key — never guess on duplicates.
                        val matched = direct ?: run {
                            val unlinked = database.messageDao()
                                .restoreCandidates(providerRow.address, providerRow.body, providerRow.date)
                                .filter {
                                    it.systemSmsId == null &&
                                        it.deletedAt == null &&
                                        it.systemMmsId == null &&
                                        it.mmsStatus == null &&
                                        it.mmsRecipients == null &&
                                        it.attachmentKinds == null &&
                                        it.id !in usedRoomIds
                                }
                            if (unlinked.size != 1) {
                                null
                            } else {
                                val key = SmsRestorePlanner.Key(providerRow.address, providerRow.body, providerRow.date)
                                val providerCount = SmsProviderSnapshot(appContext)
                                    .read(listOf(key))
                                    .count { it.key == key }
                                if (providerCount == 1) unlinked.single() else null
                            }
                        }
                        if (matched != null) {
                            usedRoomIds.add(matched.id)
                            if (matched.deletedAt != null ||
                                (otpCutoffMs != null && matched.category == Category.OTP && matched.timestamp < otpCutoffMs)
                            ) {
                                continue
                            }
                            if (!first) writer.write(",")
                            writer.write(
                                json.encodeToString(
                                    MessageBackup.serializer(),
                                    matched.toBackup(metadata).copy(isRead = providerRow.read),
                                ),
                            )
                        } else {
                            val syntheticId = ++nextSyntheticId
                            if (!first) writer.write(",")
                            writer.write(
                                json.encodeToString(
                                    MessageBackup.serializer(),
                                    MessageBackup(
                                        id = syntheticId,
                                        threadId = providerRow.threadId ?: 0L,
                                        sender = providerRow.address,
                                        normalizedSender = SenderNormalizer.normalize(providerRow.address),
                                        body = providerRow.body,
                                        timestamp = providerRow.date,
                                        isRead = providerRow.read,
                                        isArchived = false,
                                        category = Category.UNKNOWN.name,
                                        smsType = providerRow.type,
                                        sourceSubscriptionId = providerRow.subscriptionId,
                                        sourceDateSent = providerRow.dateSent,
                                        appOutgoingHint = providerRow.type == 2,
                                        appSubscriptionIdHint = providerRow.subscriptionId,
                                    ),
                                ),
                            )
                        }
                        first = false
                        messageCount++
                    }
                }
            } else {
                var afterId: Long? = null
                while (true) {
                    val page = database.messageDao().pageForBackup(afterId, 500)
                    if (page.isEmpty()) break
                    val smsMetadata = context?.let { SmsBackupMetadataLookup(it).lookup(page) }.orEmpty()
                    for (message in page) {
                        // Deleted messages and expired OTPs must never be resurrected.
                        if (message.deletedAt != null || (otpCutoffMs != null && message.category == Category.OTP && message.timestamp < otpCutoffMs)) continue
                        if (!first) writer.write(",")
                        writer.write(json.encodeToString(MessageBackup.serializer(), message.toBackup(smsMetadata[message.id])))
                        first = false
                        messageCount++
                    }
                    afterId = page.last().id
                }
            }
            writer.write("]")
            array("accounts", database.accountDao().getAll().map { it.toBackup() }, AccountBackup.serializer())
            val transactions = database.transactionDao().getAll().map { it.toBackup() }
            transactionCount = transactions.size
            array("transactions", transactions, TransactionBackup.serializer())
            val rules = database.ruleDao().getBySource(RuleSources.USER).map { it.toBackup() }
            ruleCount = rules.size
            array("rules", rules, RuleBackup.serializer())
            array("reminders", database.reminderDao().getAll().map { it.toBackup() }, ReminderBackup.serializer())
            array("pins", database.threadPinDao().getAll().map { it.toBackup() }, PinBackup.serializer())
            writer.write("}")
            writer.flush()
        }
        Diag.i(
            TAG,
            "backup exported",
            count("messages", messageCount),
            count("transactions", transactionCount),
            count("rules", ruleCount),
            flag("otpCutoff", otpCutoffMs != null),
        )
    }

    /**
     * Replaces the database contents with the backup read from [input].
     *
     * Safety properties:
     * - the ENTIRE document is decoded and mapped to entities BEFORE any
     *   mutation, so a malformed file leaves the database untouched;
     * - unknown enum values never throw - they are defaulted or their row is
     *   skipped, tallied in the returned [RestoreResult];
     * - delete + insert run in one transaction, so a mid-restore failure
     *   rolls back to the pre-restore state;
     * - bundled/community rules are never replaced from the file; restored
     *   rules are forced to user source with namespaced ids.
     *
     * @throws IllegalArgumentException when the stream is not a valid backup
     * or was created by a newer app version.
     */
    /** Checks a database backup without modifying the database. */
    @OptIn(ExperimentalSerializationApi::class)
    fun validateFrom(input: InputStream): Int {
        val document = try {
            json.decodeFromStream(BackupDocument.serializer(), input)
        } catch (e: Exception) {
            throw IllegalArgumentException("Not a valid backup file", e)
        }
        require(document.formatVersion in 1..BackupDocument.FORMAT_VERSION) { "Unsupported backup format" }
        val issues = RestoreIssues()
        document.messages.forEach { it.toEntity(issues) }
        document.accounts.forEach { it.toEntity(issues) }
        document.transactions.forEach { it.toEntityOrNull(issues) }
        document.rules.filter { it.source == RuleSources.USER }.forEach { it.toUserEntity() }
        document.reminders.forEach { it.toEntity(issues) }
        document.pins.forEach { it.toEntity() }
        return document.messages.size
    }

    @OptIn(ExperimentalSerializationApi::class)
    suspend fun importFrom(input: InputStream): RestoreResult {
        val document =
            try {
                json.decodeFromStream(BackupDocument.serializer(), input)
            } catch (e: Exception) {
                throw IllegalArgumentException("Not a valid backup file", e)
            }
        if (document.formatVersion > BackupDocument.FORMAT_VERSION) {
            throw IllegalArgumentException(
                "Backup format ${document.formatVersion} is newer than this app supports " +
                    "(up to ${BackupDocument.FORMAT_VERSION}); update the app before restoring",
            )
        }
        require(document.formatVersion >= 1) {
            "Not a valid backup file (format ${document.formatVersion})"
        }
        // Format 1 has no SMS direction or source subscription metadata.

        // Map everything up front - validation failures happen with the
        // database untouched.
        val issues = RestoreIssues()
        val messages = document.messages.map { it.toEntity(issues) }
        val accounts = document.accounts.map { it.toEntity(issues) }
        val transactions = document.transactions.mapNotNull { it.toEntityOrNull(issues) }
        val rules =
            document.rules
                .filter { it.source == RuleSources.USER }
                .map { it.toUserEntity() }
        val reminders = document.reminders.map { it.toEntity(issues) }
        val pins = document.pins.map { it.toEntity() }

        database.withTransaction {
            database.messageDao().deleteAll()
            database.accountDao().deleteAll()
            database.transactionDao().deleteAll()
            // Bundled/community rules stay: only the user's own rules are replaced.
            database.ruleDao().deleteBySource(RuleSources.USER)
            database.reminderDao().deleteAll()
            database.threadPinDao().deleteAll()

            database.messageDao().insertAll(messages)
            database.accountDao().insertAll(accounts)
            database.transactionDao().insertAll(transactions)
            database.ruleDao().insertAll(rules)
            database.reminderDao().insertAll(reminders)
            // Pins are keyed by normalized sender, so they reattach to
            // whatever thread ids the restored messages carry.
            database.threadPinDao().upsertAll(pins)
            // The file carries the keys and thread ids of the app that WROTE
            // it - possibly the pre-#42 ten-digit key that split one person
            // into two threads. Re-key under the current rules so a restore
            // never brings the split back; pins follow their rows. Provider
            // thread ids are device-local and not in the file, so this runs
            // on sender keys alone.
            ThreadRekeyer.rekey(database.openHelper.writableDatabase)
        }
        // The user rules were replaced: the classifier's cached snapshot must
        // not classify the next message with the pre-restore set.
        rulesRevision.bump()
        Diag.i(
            TAG,
            "backup restored",
            count("formatVersion", document.formatVersion),
            count("messages", messages.size),
            count("transactions", transactions.size),
            count("rules", rules.size),
            count("defaulted", issues.defaultedValues),
            count("skipped", issues.skippedRows),
        )
        return RestoreResult(
            messages = messages.size,
            accounts = accounts.size,
            transactions = transactions.size,
            rules = rules.size,
            reminders = reminders.size,
            defaultedValues = issues.defaultedValues,
            skippedRows = issues.skippedRows,
        )
    }

    /**
     * Non-destructive restore that reconciles eligible SMS into Android's
     * shared SMS provider via [SmsRestoreSession] and merges related tables
     * with remapped message/account IDs via [RestoreRelationshipMerger].
     *
     * Existing and post-backup messages are never deleted. If any row is
     * ambiguous, stopped by a provider SIM override, or left unfinished in
     * [SmsRestoreJournal], [RestoreResult.needsReview] is `true`.
     */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun importFromWithSmsProvider(
        input: InputStream,
        workId: UUID,
        onProgress: suspend (SmsRestoreProgress) -> Unit = {},
    ): RestoreResult {
        val appContext = checkNotNull(context) { "Android context is required for SMS provider restore" }
        val document =
            try {
                json.decodeFromStream(BackupDocument.serializer(), input)
            } catch (e: Exception) {
                throw IllegalArgumentException("Not a valid backup file", e)
            }
        if (document.formatVersion > BackupDocument.FORMAT_VERSION) {
            throw IllegalArgumentException(
                "Backup format ${document.formatVersion} is newer than this app supports " +
                    "(up to ${BackupDocument.FORMAT_VERSION}); update the app before restoring",
            )
        }
        require(document.formatVersion >= 1) {
            "Not a valid backup file (format ${document.formatVersion})"
        }

        val smsOutcome =
            SmsRestoreJournal(appContext).use { journal ->
                SmsRestoreSession(appContext, database, journal).apply(workId, document.messages) { p ->
                    onProgress(SmsRestoreProgress(p.processed, p.total, p.linked, p.inserted, p.deferred))
                }
            }
        val mergeOutcome = RestoreRelationshipMerger(database).merge(document, smsOutcome.localIds)
        if (mergeOutcome.rulesMerged > 0) {
            rulesRevision.bump()
        }
        val needsReview = smsOutcome.needsReview || smsOutcome.unfinishedJournalRows.isNotEmpty()
        Diag.i(
            TAG,
            "safe sms restore finished",
            count("formatVersion", document.formatVersion),
            count("linked", smsOutcome.linked),
            count("providerInserted", smsOutcome.inserted),
            count("smsDeferred", smsOutcome.deferred),
            count("unknownDirection", smsOutcome.unknownDirection),
            flag("needsReview", needsReview),
            count("transactions", mergeOutcome.transactionsMerged),
            count("rules", mergeOutcome.rulesMerged),
        )
        return RestoreResult(
            messages = smsOutcome.linked,
            accounts = mergeOutcome.accountsMerged,
            transactions = mergeOutcome.transactionsMerged,
            rules = mergeOutcome.rulesMerged,
            reminders = mergeOutcome.remindersMerged,
            defaultedValues = mergeOutcome.issues.defaultedValues,
            skippedRows =
                mergeOutcome.issues.skippedRows +
                    mergeOutcome.transactionsDeferred +
                    mergeOutcome.remindersDeferred,
            providerInserted = smsOutcome.inserted,
            smsDeferred = smsOutcome.deferred,
            unknownDirection = smsOutcome.unknownDirection,
            needsReview = needsReview,
            providerAssignedSim = smsOutcome.providerAssignedSim,
            deferredDuplicate = smsOutcome.deferredDuplicate,
            deferredDeleted = smsOutcome.deferredDeleted,
            deferredConflict = smsOutcome.deferredConflict,
            roomOnly = smsOutcome.roomOnly,
        )
    }

    private companion object {
        const val TAG = "Backup"
    }
}
