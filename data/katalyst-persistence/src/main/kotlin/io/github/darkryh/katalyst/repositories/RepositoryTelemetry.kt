package io.github.darkryh.katalyst.repositories

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import java.sql.SQLException
import java.util.concurrent.atomic.LongAdder

/** Process-wide counters for the framework-provided [CrudRepository] operations. */
@KatalystInternalApi
object RepositoryTelemetry {
    internal val saves = LongAdder()
    internal val inserts = LongAdder()
    internal val updates = LongAdder()
    internal val fallbacks = LongAdder()
    internal val hits = LongAdder()
    internal val misses = LongAdder()
    internal val deletes = LongAdder()
    internal val invalidMappings = LongAdder()
    internal val sqlFailures = LongAdder()

    /** Aggregate operation counts. Batch saves count once per entity. */
    data class Counts(
        val saves: Long,
        val inserts: Long,
        val updates: Long,
        val fallbacks: Long,
        val hits: Long,
        val misses: Long,
        val deletes: Long,
        val invalidMappings: Long,
        val sqlFailures: Long,
    )

    /** Reads the cumulative counters without resetting them. */
    fun counts(): Counts = Counts(
        saves.sum(), inserts.sum(), updates.sum(), fallbacks.sum(), hits.sum(), misses.sum(),
        deletes.sum(), invalidMappings.sum(), sqlFailures.sum(),
    )

    internal inline fun <T> sql(block: () -> T): T = try {
        block()
    } catch (failure: SQLException) {
        sqlFailures.increment()
        throw failure
    }
}
