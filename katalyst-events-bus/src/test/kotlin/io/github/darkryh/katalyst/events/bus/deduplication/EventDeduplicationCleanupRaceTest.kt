package io.github.darkryh.katalyst.events.bus.deduplication

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlin.random.Random
import kotlin.test.assertEquals

/** Checks that cleanup and a concurrent refresh leave the same final state in either order. */
@DisplayName("InMemoryEventDeduplicationStore - cleanup must never delete a fresh mark")
class EventDeduplicationCleanupRaceTest {

    @Test
    @DisplayName("an event re-marked concurrently with cleanup remains published")
    fun freshMarkSurvivesConcurrentCleanup() = runBlocking {
        val ids = List(1_000) { "event-$it" }
        val refreshed = ids.filterIndexed { index, _ -> index % 5 == 0 }
        val store = InMemoryEventDeduplicationStore()
        ids.forEach { store.markAsPublished(it, 1_000) }
        val start = CyclicBarrier(2)

        val cleaner = async(Dispatchers.IO) {
            start.await(10, TimeUnit.SECONDS)
            store.deletePublishedBefore(2_000)
        }
        val writer = async(Dispatchers.IO) {
            start.await(10, TimeUnit.SECONDS)
            refreshed.forEach { store.markAsPublished(it, 3_000) }
        }
        awaitAll(cleaner, writer)

        assertEquals(refreshed.size, store.getPublishedCount())
        assertEquals(refreshed, ids.filter { store.isEventPublished(it) })
    }

    @Test
    @DisplayName("deletePublishedBefore removes exactly the strictly-older records and reports the real count")
    fun deletePublishedBeforeIsExact() = runBlocking {
        val random = Random(20_260_818)

        repeat(1_000) {
            val size = random.nextInt(1, 40)
            val cutoff = random.nextLong(0, 1_000)
            val store = InMemoryEventDeduplicationStore(maxEntries = 64)

            val stamps = (0 until size).associate { "e-$it" to random.nextLong(0, 1_000) }
            stamps.forEach { (id, ts) -> store.markAsPublished(id, ts) }

            val expectedDeleted = stamps.count { it.value < cutoff }

            assertEquals(
                expectedDeleted,
                store.deletePublishedBefore(cutoff),
                "deletePublishedBefore must report the number of records it actually removed"
            )
            assertEquals(size - expectedDeleted, store.getPublishedCount())
            stamps.forEach { (id, ts) ->
                assertEquals(
                    ts >= cutoff,
                    store.isEventPublished(id),
                    "record $id (ts=$ts) with cutoff $cutoff"
                )
            }
        }
    }
}
