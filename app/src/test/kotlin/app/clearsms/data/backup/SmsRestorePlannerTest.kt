package app.clearsms.data.backup

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

class SmsRestorePlannerTest {
    private val key = SmsRestorePlanner.Key("synthetic", "test message", 1234L)
    private fun backup(id: Long = 1, type: Int? = 1, key: SmsRestorePlanner.Key = this.key) =
        SmsRestorePlanner.BackupRow(id, key, type)
    private fun provider(id: Long = 20, type: Int = 1, key: SmsRestorePlanner.Key = this.key) =
        SmsRestorePlanner.ProviderRow(id, key, type)

    @Test
    fun exactUniqueMatchDoesNotInsert() {
        val result = SmsRestorePlanner.plan(listOf(backup()), listOf(provider()))[1]
        assertThat(result).isEqualTo(SmsRestorePlanner.Decision.Matched(20, 1))
    }

    @Test
    fun knownMissingSentSmsIsPlannedForInsertion() {
        val result = SmsRestorePlanner.plan(listOf(backup(type = 2)), emptyList())[1]
        assertThat(result).isEqualTo(SmsRestorePlanner.Decision.Insert(2))
    }

    @Test
    fun legacyUnknownWithoutMatchIsNotInvented() {
        val result = SmsRestorePlanner.plan(listOf(backup(type = null)), emptyList())[1]
        assertThat(result).isEqualTo(SmsRestorePlanner.Decision.Unresolved(SmsRestorePlanner.Reason.UNKNOWN_DIRECTION))
    }

    @Test
    fun legacyUniqueExistingMatchGetsProviderDirection() {
        val result = SmsRestorePlanner.plan(listOf(backup(type = null)), listOf(provider(type = 2)))[1]
        assertThat(result).isEqualTo(SmsRestorePlanner.Decision.Matched(20, 2))
    }

    @Test
    fun identicalRowsAreNotSilentlyCollapsed() {
        val result = SmsRestorePlanner.plan(listOf(backup(id = 1), backup(id = 2)), listOf(provider()))
        assertThat(result.values).containsExactly(
            SmsRestorePlanner.Decision.Unresolved(SmsRestorePlanner.Reason.AMBIGUOUS_MATCH),
            SmsRestorePlanner.Decision.Unresolved(SmsRestorePlanner.Reason.AMBIGUOUS_MATCH),
        )
    }

    @Test
    fun senderVariantAndOppositeDirectionAreAmbiguous() {
        val variant = key.copy(address = "+91-synthetic")
        val byAddress = SmsRestorePlanner.plan(listOf(backup()), listOf(provider(key = variant)))[1]
        val byDirection = SmsRestorePlanner.plan(listOf(backup()), listOf(provider(type = 2)))[1]
        val expected = SmsRestorePlanner.Decision.Unresolved(SmsRestorePlanner.Reason.AMBIGUOUS_MATCH)
        assertThat(byAddress).isEqualTo(expected)
        assertThat(byDirection).isEqualTo(expected)
    }

    @Test
    fun unsupportedTypesAndDuplicateBackupIdsAreRejected() {
        assertThat(SmsRestorePlanner.plan(listOf(backup(type = 5)), emptyList())[1])
            .isEqualTo(SmsRestorePlanner.Decision.Unresolved(SmsRestorePlanner.Reason.INVALID_TYPE))
        assertThrows(IllegalArgumentException::class.java) {
            SmsRestorePlanner.plan(listOf(backup(), backup()), emptyList())
        }
    }
}
