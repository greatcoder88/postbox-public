package app.clearsms.data.backup

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.clearsms.data.db.ClearSmsDatabase
import app.clearsms.data.db.MessageEntity
import app.clearsms.domain.model.Category
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomSmsRestoreLinkerTest {
    private lateinit var db: ClearSmsDatabase
    private lateinit var linker: RoomSmsRestoreLinker
    private val backup = MessageBackup(
        id = 1, threadId = 123, sender = "TEST", normalizedSender = "TEST",
        body = "synthetic", timestamp = 1000, isRead = true, isArchived = true,
        category = "PERSONAL", smsType = 2, sourceSubscriptionId = 999,
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            ClearSmsDatabase::class.java,
        ).allowMainThreadQueries().build()
        linker = RoomSmsRestoreLinker(db)
    }

    @After fun tearDown() = db.close()

    private fun current(body: String = "synthetic", systemId: Long? = null) = MessageEntity(
        id = 0, threadId = 1, sender = "TEST", normalizedSender = "TEST",
        body = body, timestamp = 1000, category = Category.PERSONAL,
        systemSmsId = systemId,
    )

    @Test
    fun addsWithoutReplacingCurrentMessagesOrReusingBackupId() = runBlocking {
        val otherId = db.messageDao().insert(current(body = "new message"))
        val result = linker.link(backup, providerId = 50, providerType = 2, verifiedProviderSubscriptionId = 7)
        assertThat(result).isInstanceOf(RoomSmsRestoreLinker.Result.Linked::class.java)
        val linked = result as RoomSmsRestoreLinker.Result.Linked
        assertThat(linked.created).isTrue()
        assertThat(linked.localId).isNotEqualTo(otherId)
        assertThat(db.messageDao().getById(otherId)?.body).isEqualTo("new message")
        val restored = db.messageDao().getById(linked.localId)!!
        assertThat(restored.systemSmsId).isEqualTo(50)
        assertThat(restored.isOutgoing).isTrue()
        assertThat(restored.subscriptionId).isEqualTo(7)
        assertThat(restored.isArchived).isTrue()
    }

    @Test
    fun uniqueExistingRoomRowKeepsUserReadStateAndDoesNotGetDuplicated() = runBlocking {
        val existing = db.messageDao().insert(current().copy(isRead = false))
        val result = linker.link(backup, 50, 2)
        assertThat(result).isEqualTo(RoomSmsRestoreLinker.Result.Linked(existing, false))
        assertThat(db.messageDao().getAll()).hasSize(1)
        assertThat(db.messageDao().getById(existing)?.isRead).isFalse()
        assertThat(db.messageDao().getById(existing)?.isOutgoing).isTrue()
        assertThat(db.messageDao().getById(existing)?.subscriptionId).isNull()
    }

    @Test
    fun duplicateCandidatesAreNotModified() = runBlocking {
        db.messageDao().insert(current())
        db.messageDao().insert(current())
        assertThat(linker.link(backup, 50, 2)).isEqualTo(RoomSmsRestoreLinker.Result.ReviewRequired)
        assertThat(db.messageDao().getAll()).hasSize(2)
    }

    @Test
    fun deletedRoomRowIsNotResurrected() = runBlocking {
        val id = db.messageDao().insert(current().copy(deletedAt = 42))
        assertThat(linker.link(backup, 50, 2)).isEqualTo(RoomSmsRestoreLinker.Result.ReviewRequired)
        assertThat(db.messageDao().getById(id)?.deletedAt).isEqualTo(42)
    }

    @Test
    fun conflictingVerifiedSubscriptionRequiresReview() = runBlocking {
        val id = db.messageDao().insert(current().copy(subscriptionId = 3))
        assertThat(linker.link(backup, 50, 2, verifiedProviderSubscriptionId = 7))
            .isEqualTo(RoomSmsRestoreLinker.Result.ReviewRequired)
        assertThat(db.messageDao().getById(id)?.systemSmsId).isNull()
    }

    @Test
    fun reusedProviderIdentityRequiresReview() = runBlocking {
        db.messageDao().insert(current(body = "different", systemId = 50))
        assertThat(linker.link(backup, 50, 2)).isEqualTo(RoomSmsRestoreLinker.Result.ReviewRequired)
        assertThat(db.messageDao().getAll()).hasSize(1)
    }

    @Test
    fun existingRowPreservesCurrentCategoryWhenBackupHasDifferentCategory() = runBlocking {
        val linkedId = db.messageDao().insert(
            current(systemId = 50).copy(category = Category.PERSONAL, isOutgoing = true),
        )
        val unlinkedId = db.messageDao().insert(
            current(body = "synthetic-unlinked", systemId = null).copy(category = Category.IMPORTANT),
        )
        val recategorizedLinked = backup.copy(category = Category.OTP.name)
        val recategorizedUnlinked = backup.copy(id = 2, body = "synthetic-unlinked", category = Category.PROMOTIONAL.name)

        assertThat(linker.link(recategorizedLinked, providerId = 50, providerType = 2))
            .isEqualTo(RoomSmsRestoreLinker.Result.Linked(linkedId, false))
        assertThat(linker.link(recategorizedUnlinked, providerId = 51, providerType = 2))
            .isEqualTo(RoomSmsRestoreLinker.Result.Linked(unlinkedId, false))

        assertThat(db.messageDao().getById(linkedId)?.category).isEqualTo(Category.PERSONAL)
        assertThat(db.messageDao().getById(unlinkedId)?.category).isEqualTo(Category.IMPORTANT)
    }
}
