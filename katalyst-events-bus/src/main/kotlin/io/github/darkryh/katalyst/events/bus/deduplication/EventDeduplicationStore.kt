package io.github.darkryh.katalyst.events.bus.deduplication

import org.slf4j.LoggerFactory
import java.util.TreeMap

/**
 * Stores information about published events to prevent duplicate publishing.
 *
 * When a service retries a transaction that publishes events, the event
 * deduplication store ensures the same event is not published twice.
 *
 * **Usage:**
 * 1. Before publishing an event, check if it's already been published
 * 2. If not published, publish it
 * 3. After successful publishing, mark it as published
 *
 * **Cleanup:**
 * Old published event records should be cleaned up periodically to prevent
 * unbounded memory growth. See deletePublishedBefore() for cleanup.
 */
interface EventDeduplicationStore {

    /**
     * Check if an event has already been published.
     *
     * @param eventId The unique event ID
     * @return true if event was previously published, false otherwise
     */
    suspend fun isEventPublished(eventId: String): Boolean

    /**
     * Mark an event as published.
     *
     * Call this after successfully publishing an event.
     *
     * @param eventId The unique event ID
     * @param publishedAtMillis Timestamp when event was published (default: now)
     */
    suspend fun markAsPublished(eventId: String, publishedAtMillis: Long = System.currentTimeMillis())

    /**
     * Claims an event for delivery. The default only checks for prior publication.
     * The adapter records publication with [markAsPublished] after successful delivery.
     * Custom stores must override both [tryClaim] and [releaseClaim] for atomic
     * cross-publisher delivery guarantees and recovery after failed delivery.
     */
    suspend fun tryClaim(eventId: String): Boolean = !isEventPublished(eventId)

    /** Releases a claim after failed delivery. The default has no reservation to release. */
    suspend fun releaseClaim(eventId: String) {}

    /**
     * Delete old published event records for cleanup.
     *
     * Call this periodically to prevent memory growth. For example, delete
     * records older than 7 days to keep dedup records but free memory.
     *
     * @param beforeMillis Delete records published before this timestamp
     * @return Number of records deleted
     */
    suspend fun deletePublishedBefore(beforeMillis: Long): Int

    /**
     * Get count of published events (for monitoring).
     *
     * @return Number of published event records
     */
    suspend fun getPublishedCount(): Int
}

/**
 * In-memory implementation of EventDeduplicationStore.
 *
 * Thread-safe and suitable for single-node systems.
 * For distributed systems, consider using a persistent store (database, Redis).
 */
class InMemoryEventDeduplicationStore(
    private val maxEntries: Int = 100_000,
    private val retentionMillis: Long = 7L * 24 * 60 * 60 * 1_000,
) : EventDeduplicationStore {

    private val logger = LoggerFactory.getLogger(InMemoryEventDeduplicationStore::class.java)

    private val evictionLock = Any()
    private val publishedEvents = LinkedHashMap<String, Long>()
    // Insertion order doubles as expiry order until a caller supplies an earlier timestamp.
    private var timestampIndex: TreeMap<Long, MutableSet<String>>? = null
    private var latestTimestamp = Long.MIN_VALUE
    private val claims = mutableSetOf<String>()

    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(retentionMillis >= 0) { "retentionMillis must be non-negative" }
    }

    override suspend fun isEventPublished(eventId: String): Boolean {
        val isPublished = synchronized(evictionLock) { publishedEvents.containsKey(eventId) || eventId in claims }
        if (isPublished) {
            logger.debug("Event dedup check: {} - Already published", eventId)
        }
        return isPublished
    }

    override suspend fun markAsPublished(eventId: String, publishedAtMillis: Long) {
        synchronized(evictionLock) {
            claims.remove(eventId)
            publishedEvents[eventId]?.let { removePublished(eventId, it) }
            if (timestampIndex == null && publishedAtMillis < latestTimestamp) {
                timestampIndex = TreeMap<Long, MutableSet<String>>().also { index ->
                    for ((id, timestamp) in publishedEvents) {
                        index.getOrPut(timestamp) { mutableSetOf() }.add(id)
                    }
                }
            }
            publishedEvents[eventId] = publishedAtMillis
            latestTimestamp = maxOf(latestTimestamp, publishedAtMillis)
            timestampIndex?.getOrPut(publishedAtMillis) { mutableSetOf() }?.add(eventId)
            if (publishedEvents.size > maxEntries) {
                val expiry = publishedAtMillis.coerceAtLeast(Long.MIN_VALUE + retentionMillis) - retentionMillis
                deleteExpired(expiry)
                while (publishedEvents.size > maxEntries) {
                    val oldest = publishedEvents.entries.iterator().next()
                    removePublished(oldest.key, oldest.value)
                }
            }
        }
        logger.debug("Event marked as published: {} (timestamp: {})", eventId, publishedAtMillis)
    }

    override suspend fun tryClaim(eventId: String): Boolean = synchronized(evictionLock) {
        if (publishedEvents.containsKey(eventId)) false else claims.add(eventId)
    }

    override suspend fun releaseClaim(eventId: String) {
        synchronized(evictionLock) { claims.remove(eventId) }
    }

    // Both indexes are updated under the same lock, and removal checks the indexed timestamp.
    private fun removePublished(eventId: String, timestamp: Long): Boolean {
        if (!publishedEvents.remove(eventId, timestamp)) return false
        timestampIndex?.let { index ->
            val ids = index.getValue(timestamp)
            ids.remove(eventId)
            if (ids.isEmpty()) index.remove(timestamp)
        }
        return true
    }

    private fun deleteExpired(beforeMillis: Long): Int {
        var count = 0
        val index = timestampIndex
        if (index == null) {
            val iterator = publishedEvents.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value >= beforeMillis) break
                iterator.remove()
                count++
            }
        } else {
            while (true) {
                val oldest = index.firstEntry() ?: break
                if (oldest.key >= beforeMillis) break
                val ids = index.pollFirstEntry().value
                for (id in ids) if (publishedEvents.remove(id, oldest.key)) count++
            }
        }
        if (publishedEvents.isEmpty()) {
            timestampIndex = null
            latestTimestamp = Long.MIN_VALUE
        }
        return count
    }

    override suspend fun deletePublishedBefore(beforeMillis: Long): Int =
        synchronized(evictionLock) { deleteExpired(beforeMillis) }

    override suspend fun getPublishedCount(): Int =
        synchronized(evictionLock) { publishedEvents.size }

}

/**
 * No-op implementation for testing or when deduplication is disabled.
 *
 * Accepts all events as "not published" - useful for testing where
 * you want events to be published multiple times.
 */
class NoOpEventDeduplicationStore : EventDeduplicationStore {

    override suspend fun tryClaim(eventId: String): Boolean = true

    override suspend fun isEventPublished(eventId: String): Boolean = false

    override suspend fun markAsPublished(eventId: String, publishedAtMillis: Long) {
        // No-op
    }

    override suspend fun deletePublishedBefore(beforeMillis: Long): Int = 0

    override suspend fun getPublishedCount(): Int = 0
}
