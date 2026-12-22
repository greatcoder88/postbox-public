package app.clearsms.data.backup

import com.google.common.truth.Truth.assertThat
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertThrows
import org.junit.Test

class SmsRestoreCoordinatorTest {
    @Test
    fun importPageYieldsDuringActiveRestoreAndResumesAfterward() = runBlocking {
        assertThat(SmsRestoreCoordinator.isRestoreActive()).isFalse()
        var importRanDuringRestore = false

        SmsRestoreCoordinator.withRestore {
            assertThat(SmsRestoreCoordinator.isRestoreActive()).isTrue()
            val result = SmsRestoreCoordinator.tryWithImportPage {
                importRanDuringRestore = true
                "ran"
            }
            assertThat(result).isNull()
        }

        assertThat(importRanDuringRestore).isFalse()
        assertThat(SmsRestoreCoordinator.isRestoreActive()).isFalse()
        assertThat(SmsRestoreCoordinator.tryWithImportPage { "resumed" }).isEqualTo("resumed")
    }

    @Test
    fun activeFlagResetsWhenRestoreThrows() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                SmsRestoreCoordinator.withRestore {
                    assertThat(SmsRestoreCoordinator.isRestoreActive()).isTrue()
                    throw IllegalStateException("boom")
                }
            }
        }
        assertThat(SmsRestoreCoordinator.isRestoreActive()).isFalse()
        runBlocking {
            assertThat(SmsRestoreCoordinator.tryWithImportPage { "ok" }).isEqualTo("ok")
        }
    }

    @Test
    fun concurrentRestoresSerializeWithoutOverlap() = runBlocking {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()

        val first = async {
            SmsRestoreCoordinator.withRestore {
                val now = active.incrementAndGet()
                maxActive.accumulateAndGet(now, ::maxOf)
                firstEntered.complete(Unit)
                releaseFirst.await()
                active.decrementAndGet()
            }
        }
        firstEntered.await()
        val second = async {
            SmsRestoreCoordinator.withRestore {
                val now = active.incrementAndGet()
                maxActive.accumulateAndGet(now, ::maxOf)
                delay(10)
                active.decrementAndGet()
            }
        }
        delay(20)
        assertThat(maxActive.get()).isEqualTo(1)
        releaseFirst.complete(Unit)
        first.await()
        second.await()
        assertThat(maxActive.get()).isEqualTo(1)
        assertThat(SmsRestoreCoordinator.isRestoreActive()).isFalse()
    }
}
