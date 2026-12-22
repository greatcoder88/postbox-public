package app.clearsms.data.backup

/**
 * Conservative, side-effect-free planning for SMS provider reconciliation.
 *
 * Values are private message data and must never be logged. Callers must supply
 * a complete provider snapshot and keep it current until applying the plan.
 * An incomplete query is an error, not an empty snapshot.
 *
 * This is intentionally not wired into restore until the application and
 * recovery journal are implemented and verified.
 */
internal object SmsRestorePlanner {
    internal data class Key(val address: String, val body: String, val date: Long)
    internal data class BackupRow(val id: Long, val key: Key, val type: Int?)
    internal data class ProviderRow(
        val id: Long, val key: Key, val type: Int,
        val subscriptionId: Int? = null, val threadId: Long? = null,
    )
    internal enum class Reason { UNKNOWN_DIRECTION, AMBIGUOUS_MATCH, INVALID_TYPE }
    internal sealed interface Decision {
        data class Matched(val providerId: Long, val type: Int) : Decision
        data class Insert(val type: Int) : Decision
        data class Unresolved(val reason: Reason) : Decision
    }

    /**
     * A unique exact match is usable; duplicate/cross-address candidates are
     * unresolved rather than silently merging messages. Backup ids must be
     * unique so callers can attach results without losing an item.
     */
    internal fun plan(backup: List<BackupRow>, provider: List<ProviderRow>): Map<Long, Decision> {
        require(backup.map { it.id }.distinct().size == backup.size) { "Duplicate backup row id" }
        val backupsByKey = backup.groupBy { it.key }
        val providerByKey = provider.groupBy { it.key }
        val providerByBodyTime = provider.groupBy { it.key.body to it.key.date }
        return buildMap {
            for ((key, rows) in backupsByKey) {
                val candidates = providerByKey[key].orEmpty()
                for (row in rows) {
                    val decision = when {
                        row.type != null && row.type !in 1..2 -> Decision.Unresolved(Reason.INVALID_TYPE)
                        rows.size != 1 || candidates.size > 1 -> Decision.Unresolved(Reason.AMBIGUOUS_MATCH)
                        candidates.size == 1 -> {
                            val match = candidates.single()
                            if (match.type !in 1..2 || (row.type != null && row.type != match.type)) {
                                Decision.Unresolved(Reason.AMBIGUOUS_MATCH)
                            } else {
                                Decision.Matched(match.id, match.type)
                            }
                        }
                        providerByBodyTime[key.body to key.date].orEmpty().isNotEmpty() ->
                            Decision.Unresolved(Reason.AMBIGUOUS_MATCH)
                        row.type == null -> Decision.Unresolved(Reason.UNKNOWN_DIRECTION)
                        else -> Decision.Insert(row.type)
                    }
                    put(row.id, decision)
                }
            }
        }
    }
}
