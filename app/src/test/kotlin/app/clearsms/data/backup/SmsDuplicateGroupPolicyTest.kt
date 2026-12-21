package app.clearsms.data.backup

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class SmsDuplicateGroupPolicyTest {
    private val ids = listOf(100L, 101L)
    private fun linked(id: Long, provider: Long) = SmsDuplicateGroupPolicy.JournalItem(
        id, SmsDuplicateGroupPolicy.Phase.LINKED, provider,
    )

    @Test fun emptyBaselineRestoresTheExactBackupMultiplicity() {
        assertThat(SmsDuplicateGroupPolicy.decide(ids, emptyList(), emptyList(), true))
            .isEqualTo(SmsDuplicateGroupPolicy.Decision.InsertNext(100))
        assertThat(SmsDuplicateGroupPolicy.decide(ids, listOf(1), listOf(linked(100, 1)), true))
            .isEqualTo(SmsDuplicateGroupPolicy.Decision.InsertNext(101))
        assertThat(SmsDuplicateGroupPolicy.decide(ids, listOf(1, 2),
            listOf(linked(100, 1), linked(101, 2)), true))
            .isEqualTo(SmsDuplicateGroupPolicy.Decision.Complete)
    }

    @Test fun populatedBaselineOrUnexpectedProviderRowsAreNeverAssumedToBeOurs() {
        assertThat(SmsDuplicateGroupPolicy.decide(ids, emptyList(), emptyList(), false))
            .isEqualTo(SmsDuplicateGroupPolicy.Decision.Review)
        assertThat(SmsDuplicateGroupPolicy.decide(ids, listOf(1, 2), listOf(linked(100, 1)), true))
            .isEqualTo(SmsDuplicateGroupPolicy.Decision.Review)
        assertThat(SmsDuplicateGroupPolicy.decide(ids, emptyList(), listOf(linked(100, 1)), true))
            .isEqualTo(SmsDuplicateGroupPolicy.Decision.Review)
    }

    @Test fun interruptedInsertsRequireReviewAndRecordedInsertsResumeLinking() {
        val pending = SmsDuplicateGroupPolicy.JournalItem(100, SmsDuplicateGroupPolicy.Phase.PENDING, null)
        val applied = SmsDuplicateGroupPolicy.JournalItem(100, SmsDuplicateGroupPolicy.Phase.APPLIED, 1)
        assertThat(SmsDuplicateGroupPolicy.decide(ids, emptyList(), listOf(pending), true))
            .isEqualTo(SmsDuplicateGroupPolicy.Decision.Review)
        assertThat(SmsDuplicateGroupPolicy.decide(listOf(100), listOf(1), listOf(applied), true))
            .isEqualTo(SmsDuplicateGroupPolicy.Decision.ResumeLink(100, 1))
    }

    @Test fun malformedAndDuplicateIdentitiesNeverAuthorizeAnInsert() {
        assertThat(SmsDuplicateGroupPolicy.decide(listOf(100, 100), emptyList(), emptyList(), true))
            .isEqualTo(SmsDuplicateGroupPolicy.Decision.Review)
        assertThat(SmsDuplicateGroupPolicy.decide(ids, listOf(1, 1), listOf(linked(100, 1)), true))
            .isEqualTo(SmsDuplicateGroupPolicy.Decision.Review)
        assertThat(SmsDuplicateGroupPolicy.decide(ids, listOf(1), listOf(linked(999, 1)), true))
            .isEqualTo(SmsDuplicateGroupPolicy.Decision.Review)
    }
}
