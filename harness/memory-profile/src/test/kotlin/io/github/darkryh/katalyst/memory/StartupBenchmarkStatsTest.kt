package io.github.darkryh.katalyst.memory

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StartupBenchmarkStatsTest {

    @Test
    fun `parses phase lines with and without count and ignores noise`() {
        val line = "2026-01-01 12:00:00.123 [main] DEBUG i.g.d.k.startup.timing - katalyst-phase name=component-discovery ms=12.3 count=7"
        assertEquals("component-discovery" to PhaseTotal(12.3, 7), parsePhaseLine(line))
        assertEquals("katalyst-bootstrap" to PhaseTotal(950.0, null), parsePhaseLine("katalyst-phase name=katalyst-bootstrap ms=950.0"))
        assertNull(parsePhaseLine("INFO something else"))
        assertNull(parsePhaseLine("katalyst-phase name=x ms=abc"))
    }

    @Test
    fun `sums repeated phases per name`() {
        val totals = sumPhases(
            sequenceOf(
                "katalyst-phase name=config-discovery ms=1.5 count=2",
                "noise",
                "katalyst-phase name=config-discovery ms=2.0 count=3",
                "katalyst-phase name=route-discovery ms=4.0",
            )
        )
        assertEquals(PhaseTotal(3.5, 5), totals["config-discovery"])
        assertEquals(PhaseTotal(4.0, null), totals["route-discovery"])
    }

    @Test
    fun `median and percentile use documented definitions`() {
        assertEquals(3.0, median(listOf(5.0, 1.0, 3.0)))
        assertEquals(2.5, median(listOf(4.0, 1.0, 2.0, 3.0)))
        val values = (1..20).map { it.toDouble() }
        assertEquals(19.0, percentile(values, 0.95)) // nearest rank: ceil(20 * .95) = 19th
        assertEquals(20.0, percentile(values, 1.0))
        assertEquals(1.0, percentile(values, 0.0))
        assertTrue(median(emptyList()).isNaN())
    }

    @Test
    fun `summary reports metrics in boot order and renders csv and markdown`() {
        val runs = listOf(
            StartupRun(1, 1000.0, 50L * 1024 * 1024, 200_000, mapOf("route-discovery" to PhaseTotal(10.0, 3), "component-discovery" to PhaseTotal(20.0, 9))),
            StartupRun(2, 1200.0, 60L * 1024 * 1024, 220_000, mapOf("route-discovery" to PhaseTotal(14.0, 3), "component-discovery" to PhaseTotal(24.0, 9))),
        )
        val summary = summarize(runs)
        assertEquals(
            listOf("wall-time-to-health-ms", "heap-used-after-boot-mb", "rss-after-boot-mb",
                "phase:component-discovery (ms)", "phase:route-discovery (ms)"),
            summary.keys.toList(),
        )
        assertEquals(1100.0, summary.getValue("wall-time-to-health-ms").median)
        assertEquals(55.0, summary.getValue("heap-used-after-boot-mb").median)
        assertEquals(1200.0, summary.getValue("wall-time-to-health-ms").p95)

        val csv = renderRunsCsv(runs).lines()
        assertEquals("run,wallMs,heapUsedBytes,rssKb,component-discovery.ms,component-discovery.count,route-discovery.ms,route-discovery.count", csv[0])
        assertTrue(csv[1].startsWith("1,1000.000,52428800,200000,20.000,9,10.000,3"))
        assertTrue(renderSummaryMarkdown(runs, 2).contains("| phase:route-discovery (ms) | 12.0 | 14.0 | 10.0 | 14.0 |"))
        assertTrue(renderSummaryJson(runs, 2).contains("\"runs\": 2"))
    }

    @Test
    fun `logback override keeps the original config and adds the timing logger`() {
        val original = "<configuration><root level=\"INFO\"/></configuration>"
        val out = injectTimingLogger(original, "<logger name=\"t\" level=\"DEBUG\"/>")
        assertTrue(out.startsWith("<configuration><root level=\"INFO\"/>"))
        assertTrue(out.contains("<logger name=\"t\" level=\"DEBUG\"/>"))
        assertTrue(injectTimingLogger(null, "<logger name=\"t\" level=\"DEBUG\"/>").contains("<root"))
    }

    @Test
    fun `startup args default to 20 runs and 2 warmups`() {
        val dir = Files.createTempDirectory("sample").toString()
        val config = parseStartupArgs(arrayOf("--sample-dir=$dir"))
        assertEquals(20, config.runs)
        assertEquals(2, config.warmup)
        assertEquals(5, parseStartupArgs(arrayOf("--sample-dir=$dir", "--runs=5")).runs)
    }
}
