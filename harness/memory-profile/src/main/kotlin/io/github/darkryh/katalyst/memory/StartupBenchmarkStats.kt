package io.github.darkryh.katalyst.memory

import java.util.Locale
import kotlin.math.ceil

/** Total of one startup phase within a single run (a phase may log several lines). */
internal data class PhaseTotal(val ms: Double, val count: Int?)

/** One measured launch of the sample. [phases] are summed per phase name. */
internal data class StartupRun(
    val run: Int,
    val wallMs: Double,
    val heapUsedBytes: Long,
    val rssKb: Long,
    val phases: Map<String, PhaseTotal>,
)

internal data class MetricStats(val median: Double, val p95: Double, val min: Double, val max: Double)

private val PHASE_LINE = Regex("""katalyst-phase name=(\S+) ms=(\d+(?:\.\d+)?)(?: count=(\d+))?""")

/** Parses one `katalyst-phase name=<n> ms=<x.y> [count=<n>]` fragment found anywhere in [line]. */
internal fun parsePhaseLine(line: String): Pair<String, PhaseTotal>? {
    val match = PHASE_LINE.find(line) ?: return null
    val (name, ms, count) = match.destructured
    return name to PhaseTotal(ms.toDouble(), count.takeIf { it.isNotEmpty() }?.toInt())
}

/** Sums every phase line in [lines] per phase name (ms and, when present, count). */
internal fun sumPhases(lines: Sequence<String>): Map<String, PhaseTotal> {
    val totals = LinkedHashMap<String, PhaseTotal>()
    lines.forEach { line ->
        val (name, sample) = parsePhaseLine(line) ?: return@forEach
        val previous = totals[name]
        totals[name] = if (previous == null) {
            sample
        } else {
            PhaseTotal(
                ms = previous.ms + sample.ms,
                count = if (previous.count == null && sample.count == null) null
                else (previous.count ?: 0) + (sample.count ?: 0),
            )
        }
    }
    return totals
}

/** Median; the mean of the two middle values for an even number of samples. */
internal fun median(values: List<Double>): Double {
    if (values.isEmpty()) return Double.NaN
    val sorted = values.sorted()
    val mid = sorted.size / 2
    return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
}

/** Nearest-rank percentile ([fraction] in 0..1). */
internal fun percentile(values: List<Double>, fraction: Double): Double {
    if (values.isEmpty()) return Double.NaN
    val sorted = values.sorted()
    return sorted[(ceil(sorted.size * fraction).toInt() - 1).coerceIn(sorted.indices)]
}

internal fun statsOf(values: List<Double>): MetricStats = MetricStats(
    median = median(values),
    p95 = percentile(values, 0.95),
    min = values.minOrNull() ?: Double.NaN,
    max = values.maxOrNull() ?: Double.NaN,
)

private val KNOWN_PHASE_ORDER = listOf(
    "component-discovery", "config-discovery", "table-discovery", "route-discovery",
    "dependency-analysis", "instantiation", "scheduler-discovery", "katalyst-bootstrap",
)

/** Known phases first (in boot order), then any unknown ones alphabetically. */
internal fun phaseNames(runs: List<StartupRun>): List<String> {
    val seen = runs.flatMap { it.phases.keys }.toSet()
    return KNOWN_PHASE_ORDER.filter { it in seen } + (seen - KNOWN_PHASE_ORDER.toSet()).sorted()
}

/** Metric name -> stats, in report order. A phase missing from a run counts as absent, not zero. */
internal fun summarize(runs: List<StartupRun>): LinkedHashMap<String, MetricStats> {
    val result = LinkedHashMap<String, MetricStats>()
    if (runs.isEmpty()) return result
    result["wall-time-to-health-ms"] = statsOf(runs.map { it.wallMs })
    result["heap-used-after-boot-mb"] = statsOf(runs.filter { it.heapUsedBytes >= 0 }.map { it.heapUsedBytes / MIB })
    result["rss-after-boot-mb"] = statsOf(runs.filter { it.rssKb >= 0 }.map { it.rssKb / 1024.0 })
    phaseNames(runs).forEach { name ->
        result["phase:$name (ms)"] = statsOf(runs.mapNotNull { it.phases[name]?.ms })
    }
    return result
}

private const val MIB = 1024.0 * 1024.0

private fun fmt(value: Double): String = if (value.isNaN()) "n/a" else String.format(Locale.ROOT, "%.1f", value)

internal fun renderSummaryMarkdown(runs: List<StartupRun>, warmup: Int): String = buildString {
    appendLine("# Katalyst startup benchmark")
    appendLine()
    appendLine("Measured runs: ${runs.size} (warmup discarded: $warmup)")
    appendLine()
    appendLine("| metric | median | p95 | min | max |")
    appendLine("|---|---:|---:|---:|---:|")
    summarize(runs).forEach { (metric, stats) ->
        appendLine("| $metric | ${fmt(stats.median)} | ${fmt(stats.p95)} | ${fmt(stats.min)} | ${fmt(stats.max)} |")
    }
}

internal fun renderSummaryJson(runs: List<StartupRun>, warmup: Int): String {
    val metrics = summarize(runs).entries.joinToString(",\n") { (metric, s) ->
        "    \"${metric.replace("\"", "\\\"")}\": " +
            "{\"median\": ${num(s.median)}, \"p95\": ${num(s.p95)}, \"min\": ${num(s.min)}, \"max\": ${num(s.max)}}"
    }
    return "{\n  \"runs\": ${runs.size},\n  \"warmupDiscarded\": $warmup,\n  \"metrics\": {\n$metrics\n  }\n}\n"
}

private fun num(value: Double): String = if (value.isNaN()) "null" else String.format(Locale.ROOT, "%.3f", value)

internal fun renderRunsCsv(runs: List<StartupRun>): String {
    val names = phaseNames(runs)
    val header = listOf("run", "wallMs", "heapUsedBytes", "rssKb") +
        names.flatMap { listOf("$it.ms", "$it.count") }
    return buildString {
        appendLine(header.joinToString(","))
        runs.forEach { run ->
            val cells = listOf(run.run.toString(), num(run.wallMs), run.heapUsedBytes.toString(), run.rssKb.toString()) +
                names.flatMap { name ->
                    val total = run.phases[name]
                    listOf(total?.let { num(it.ms) } ?: "", total?.count?.toString() ?: "")
                }
            appendLine(cells.joinToString(","))
        }
    }
}
