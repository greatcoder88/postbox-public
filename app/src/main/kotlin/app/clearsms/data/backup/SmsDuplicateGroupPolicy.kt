package app.clearsms.data.backup

/**
 * Conservative policy for restoring indistinguishable backup rows as a group.
 *
 * This policy is deliberately not connected to the provider. Its caller must
 * durably establish and retain the empty-phone baseline before using it,
 * serialize restore operations, re-read the provider immediately before each
 * insert, and stop on process death while a write is PENDING. No SMS content
 * or identifying address is needed in this policy.
 */
internal object SmsDuplicateGroupPolicy {
    internal enum class Phase { PENDING, APPLIED, LINKED }
    internal data class JournalItem(val backupId: Long, val phase: Phase, val providerId: Long?)
    internal sealed interface Decision {
        data class InsertNext(val backupId: Long) : Decision
        data class ResumeLink(val backupId: Long, val providerId: Long) : Decision
        data object Complete : Decision
        data object Review : Decision
    }

    /**
     * An empty baseline is necessary but not sufficient. Every currently
     * visible identical provider row must be accounted for by this restore's
     * durable journal, and each recorded row must still exist. Otherwise an
     * independently arrived or deleted message makes multiplicity ambiguous.
     */
    internal fun decide(
        backupIds: List<Long>,
        providerIds: List<Long>,
        recorded: List<JournalItem>,
        emptyBaselineProven: Boolean,
    ): Decision {
        if (!emptyBaselineProven || backupIds.isEmpty()) return Decision.Review
        if (backupIds.any { it <= 0 } || backupIds.toSet().size != backupIds.size) return Decision.Review
        if (providerIds.any { it <= 0 } || providerIds.toSet().size != providerIds.size) return Decision.Review
        if (recorded.any { it.backupId !in backupIds } ||
            recorded.map { it.backupId }.toSet().size != recorded.size
        ) return Decision.Review
        if (recorded.any { it.phase == Phase.PENDING || it.providerId == null || it.providerId <= 0 }) {
            return Decision.Review
        }
        val owned = recorded.mapNotNull { it.providerId }
        if (owned.toSet().size != owned.size || owned.toSet() != providerIds.toSet()) return Decision.Review
        // Re-verify and link a durably recorded provider ID before advancing.
        val applied = recorded.firstOrNull { it.phase == Phase.APPLIED }
        if (applied != null) return Decision.ResumeLink(applied.backupId, checkNotNull(applied.providerId))
        val recordedIds = recorded.map { it.backupId }.toSet()
        val next = backupIds.firstOrNull { it !in recordedIds } ?: return Decision.Complete
        return Decision.InsertNext(next)
    }
}
