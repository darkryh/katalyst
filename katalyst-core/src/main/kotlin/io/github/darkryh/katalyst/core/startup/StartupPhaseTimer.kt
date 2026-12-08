package io.github.darkryh.katalyst.core.startup

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import org.slf4j.LoggerFactory
import java.util.Locale

/**
 * Framework-internal timing of startup phases (component discovery, config discovery, ...).
 *
 * Each measured phase emits ONE line on the dedicated logger [LOGGER_NAME] at DEBUG:
 *
 * ```
 * katalyst-phase name=<phase> ms=<millis, 1 decimal> [count=<n>]
 * ```
 *
 * A phase that runs several times may log several lines; consumers (the startup benchmark in
 * `harness/memory-profile`) sum them by name. When DEBUG is off the cost is two
 * [System.nanoTime] reads and one `isDebugEnabled` check per phase.
 *
 * Phase names are part of the benchmark contract: keep them stable.
 */
@KatalystInternalApi
object StartupPhaseTimer {
    /** Logger every phase line is written to. */
    const val LOGGER_NAME: String = "io.github.darkryh.katalyst.startup.timing"

    const val CLASSPATH_INDEX: String = "classpath-index"
    const val COMPONENT_DISCOVERY: String = "component-discovery"
    const val CONFIG_DISCOVERY: String = "config-discovery"
    const val TABLE_DISCOVERY: String = "table-discovery"
    const val ROUTE_DISCOVERY: String = "route-discovery"
    const val DEPENDENCY_ANALYSIS: String = "dependency-analysis"
    const val INSTANTIATION: String = "instantiation"
    const val SCHEDULER_DISCOVERY: String = "scheduler-discovery"
    const val BOOTSTRAP: String = "katalyst-bootstrap"

    private val logger = LoggerFactory.getLogger(LOGGER_NAME)

    /** Runs [block], logs the phase, and returns the block's result. [count] derives an optional item count. */
    inline fun <T> measure(name: String, count: (T) -> Int? = { null }, block: () -> T): T {
        val start = System.nanoTime()
        val result = block()
        record(name, System.nanoTime() - start, count(result))
        return result
    }

    /** Logs one phase line. [nanos] is the elapsed time; [count] is appended when non-null. */
    fun record(name: String, nanos: Long, count: Int? = null) {
        if (!logger.isDebugEnabled) return
        logger.debug(format(name, nanos, count))
    }

    /** Formats a phase line exactly as logged. Exposed for tests. */
    fun format(name: String, nanos: Long, count: Int? = null): String {
        val millis = String.format(Locale.ROOT, "%.1f", nanos / 1_000_000.0)
        return buildString {
            append("katalyst-phase name=").append(name).append(" ms=").append(millis)
            if (count != null) append(" count=").append(count)
        }
    }
}

/**
 * Sums a phase that runs many tiny times (e.g. one instantiation per component) and logs a single
 * line from [flush].
 */
@KatalystInternalApi
class PhaseAccumulator(private val name: String) {
    private var nanos = 0L
    private var count = 0

    inline fun <T> time(block: () -> T): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            add(System.nanoTime() - start)
        }
    }

    fun add(elapsedNanos: Long) {
        nanos += elapsedNanos
        count++
    }

    /** Logs the accumulated phase (count = number of timed blocks) and resets. */
    fun flush() {
        StartupPhaseTimer.record(name, nanos, count)
        nanos = 0L
        count = 0
    }
}
