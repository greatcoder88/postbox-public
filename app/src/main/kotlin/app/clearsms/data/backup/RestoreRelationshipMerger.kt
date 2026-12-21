package app.clearsms.data.backup

import androidx.room.withTransaction
import app.clearsms.data.db.ClearSmsDatabase
import app.clearsms.data.rules.RuleSources

/**
 * Non-destructive merge and ID remapping for backup tables related to SMS rows.
 *
 * Uses `messageIdMap` (backup-local message id -> target Room message id) from
 * [SmsRestoreSession.Outcome.localIds]. Existing rows are never deleted, and
 * transactions/reminders whose originating message could not be linked are
 * deferred instead of being attached to a wrong or nonexistent Room id.
 */
internal class RestoreRelationshipMerger(private val database: ClearSmsDatabase) {
    internal data class Outcome(
        val accountsMerged: Int,
        val transactionsMerged: Int,
        val transactionsDeferred: Int,
        val remindersMerged: Int,
        val remindersDeferred: Int,
        val rulesMerged: Int,
        val pinsMerged: Int,
        val issues: RestoreIssues,
    )

    internal suspend fun merge(
        document: BackupDocument,
        messageIdMap: Map<Long, Long>,
    ): Outcome {
        val issues = RestoreIssues()
        var accountsMerged = 0
        var transactionsMerged = 0
        var transactionsDeferred = 0
        var remindersMerged = 0
        var remindersDeferred = 0
        var rulesMerged = 0
        var pinsMerged = 0

        database.withTransaction {
            val accountDao = database.accountDao()
            val transactionDao = database.transactionDao()
            val reminderDao = database.reminderDao()
            val ruleDao = database.ruleDao()
            val pinDao = database.threadPinDao()

            // Map (accountNumber, bankName) -> target Room accountId so
            // restored transactions attach to the right account on this phone.
            val targetAccountByKey = mutableMapOf<Pair<String, String>, Long>()
            for (existing in accountDao.getAll()) {
                targetAccountByKey[existing.accountNumber to existing.bankName] = existing.id
            }

            for (backup in document.accounts) {
                val mapped = backup.toEntity(issues)
                val key = mapped.accountNumber to mapped.bankName
                val existing = accountDao.find(mapped.accountNumber, mapped.bankName)
                    ?: if (mapped.bankName.isEmpty()) {
                        accountDao.findBlankBank(mapped.accountNumber, mapped.type)
                    } else {
                        null
                    }
                if (existing != null) {
                    targetAccountByKey[key] = existing.id
                    // Preserve newer balance/credit data already on this device.
                    if (mapped.lastUpdated > existing.lastUpdated) {
                        accountDao.update(
                            existing.copy(
                                lastKnownBalance = mapped.lastKnownBalance ?: existing.lastKnownBalance,
                                creditLimit = mapped.creditLimit ?: existing.creditLimit,
                                lastUpdated = mapped.lastUpdated,
                            ),
                        )
                    }
                } else {
                    val insertedId = accountDao.insert(mapped.copy(id = 0))
                    targetAccountByKey[key] = insertedId
                    accountsMerged++
                }
            }

            // Deduplicate transactions conservatively against existing rows.
            data class TxKey(
                val rawSmsId: Long,
                val amount: Double,
                val typeName: String,
                val timestamp: Long,
                val accountNumber: String,
                val bankName: String,
            )
            val existingTxKeys = transactionDao.getAll().mapTo(mutableSetOf()) {
                TxKey(it.rawSmsId, it.amount, it.type.name, it.timestamp, it.accountNumber, it.bankName)
            }
            for (backup in document.transactions) {
                val targetMessageId = messageIdMap[backup.rawSmsId]
                if (targetMessageId == null) {
                    transactionsDeferred++
                    continue
                }
                val mapped = backup.toEntityOrNull(issues) ?: continue
                val txKey = TxKey(
                    targetMessageId,
                    mapped.amount,
                    mapped.type.name,
                    mapped.timestamp,
                    mapped.accountNumber,
                    mapped.bankName,
                )
                if (!existingTxKeys.add(txKey)) continue
                val remappedAccountId = targetAccountByKey[mapped.accountNumber to mapped.bankName]
                transactionDao.insert(
                    mapped.copy(
                        id = 0,
                        rawSmsId = targetMessageId,
                        accountId = remappedAccountId,
                    ),
                )
                transactionsMerged++
            }

            // Deduplicate reminders conservatively and preserve dismissedAt.
            data class ReminderKey(
                val rawSmsId: Long,
                val typeName: String,
                val dueDate: Long?,
                val totalDue: Double?,
                val accountLast4: String?,
                val bankName: String?,
            )
            val existingReminderKeys = reminderDao.getAll().mapTo(mutableSetOf()) {
                ReminderKey(it.rawSmsId, it.type.name, it.dueDate, it.totalDue, it.accountLast4, it.bankName)
            }
            for (backup in document.reminders) {
                val targetMessageId = messageIdMap[backup.rawSmsId]
                if (targetMessageId == null) {
                    remindersDeferred++
                    continue
                }
                val mapped = backup.toEntity(issues)
                val key = ReminderKey(
                    targetMessageId,
                    mapped.type.name,
                    mapped.dueDate,
                    mapped.totalDue,
                    mapped.accountLast4,
                    mapped.bankName,
                )
                if (!existingReminderKeys.add(key)) continue
                reminderDao.insert(mapped.copy(id = 0, rawSmsId = targetMessageId))
                remindersMerged++
            }

            // Merge only USER rules without overwriting rules already present.
            for (backup in document.rules) {
                if (backup.source != RuleSources.USER) continue
                val entity = backup.toUserEntity()
                if (ruleDao.getById(entity.id) == null) {
                    ruleDao.insert(entity)
                    rulesMerged++
                }
            }

            // Merge missing thread pins without altering existing pin timestamps.
            val existingPins = pinDao.getAll().mapTo(mutableSetOf()) { it.normalizedSender }
            val newPins = document.pins
                .filter { it.normalizedSender !in existingPins }
                .map { it.toEntity() }
            if (newPins.isNotEmpty()) {
                pinDao.upsertAll(newPins)
                pinsMerged = newPins.size
            }
        }

        return Outcome(
            accountsMerged = accountsMerged,
            transactionsMerged = transactionsMerged,
            transactionsDeferred = transactionsDeferred,
            remindersMerged = remindersMerged,
            remindersDeferred = remindersDeferred,
            rulesMerged = rulesMerged,
            pinsMerged = pinsMerged,
            issues = issues,
        )
    }
}
