package io.github.darkryh.katalyst.tui.ui

import io.github.darkryh.katalyst.telemetry.model.MigrationFailure
import io.github.darkryh.katalyst.telemetry.model.PhaseStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What each home tile says about its section, and when it turns amber or red. */
class SectionSummaryTest {
    private val s = sampleSnapshot

    @Test
    fun `every section of the sample says something real, never a bare zero`() {
        Section.entries.forEach { section ->
            val summary = sectionSummary(section, s)
            assertTrue(summary.text.isNotBlank(), "$section")
            assertTrue(summary.text != "0" && !summary.text.startsWith("Not reported"), "$section: ${summary.text}")
            assertTrue(summary.text.first().isUpperCase() || summary.text.first().isDigit(), "$section: ${summary.text}")
        }
    }

    @Test
    fun `sample values`() {
        assertEquals(SectionSummary("Booted in 348 ms · clean", Tone.OK), sectionSummary(Section.BOOT, s))
        assertEquals("27 keys · profile default", sectionSummary(Section.CONFIG, s).text)
        assertEquals(SectionSummary("1 applied · up to date", Tone.OK), sectionSummary(Section.MIGRATIONS, s))
        assertTrue(sectionSummary(Section.HTTP, s).text.startsWith("10 requests"), sectionSummary(Section.HTTP, s).text)
        assertTrue(sectionSummary(Section.SCHEDULER, s).text.startsWith("2 jobs"), sectionSummary(Section.SCHEDULER, s).text)
    }

    @Test
    fun `no snapshot yet reads as waiting, a missing section as not reported`() {
        Section.entries.forEach { assertEquals(SectionSummary("Waiting for data…", Tone.NEUTRAL), sectionSummary(it, null)) }
        assertEquals(SectionSummary("Not reported", Tone.NEUTRAL), sectionSummary(Section.HTTP, s.copy(http = null)))
    }

    @Test
    fun `boot failure and warnings`() {
        val boot = s.boot!!
        val failed = boot.copy(phases = boot.phases.mapIndexed { i, p -> if (i == 5) p.copy(status = PhaseStatus.FAILED) else p })
        assertEquals(SectionSummary("Failed at HTTP Server Startup", Tone.BAD), sectionSummary(Section.BOOT, s.copy(boot = failed)))
        assertEquals(Tone.WARN, sectionSummary(Section.BOOT, s.copy(boot = boot.copy(warningCount = 2))).tone)
        assertEquals(Tone.BAD, sectionSummary(Section.BOOT, s.copy(boot = boot.copy(criticalCount = 1))).tone)
    }

    @Test
    fun `server errors make HTTP red, client errors stay informative`() {
        val http = s.http!!
        assertEquals(Tone.BAD, sectionSummary(Section.HTTP, s.copy(http = http.copy(statusClassCounts = mapOf("5xx" to 1L)))).tone)
        val idle = sectionSummary(Section.HTTP, s.copy(http = http.copy(totalRequests = 0)))
        assertEquals(SectionSummary("9 routes · no requests yet", Tone.NEUTRAL), idle)
    }

    @Test
    fun `transaction, event, migration and websocket trouble`() {
        assertEquals(Tone.BAD, sectionSummary(Section.TRANSACTIONS, s.copy(transactions = s.transactions!!.copy(timedOut = 1))).tone)
        assertEquals(Tone.WARN, sectionSummary(Section.TRANSACTIONS, s.copy(transactions = s.transactions!!.copy(rolledBack = 1))).tone)
        assertEquals(
            SectionSummary("1 event with no handler", Tone.WARN),
            sectionSummary(Section.EVENTS, s.copy(events = s.events!!.copy(deadEvents = 1))),
        )
        assertEquals(Tone.BAD, sectionSummary(Section.EVENTS, s.copy(events = s.events!!.copy(handlersFailed = 2))).tone)
        val failing = s.migrations!!.copy(recentFailures = listOf(MigrationFailure(1L, "2_add_index", "lock timeout")))
        assertEquals(SectionSummary("Failed: 2_add_index", Tone.BAD), sectionSummary(Section.MIGRATIONS, s.copy(migrations = failing)))
        assertEquals(Tone.WARN, sectionSummary(Section.WEBSOCKETS, s).tone, "the sample runs without keepalive")
        assertEquals(Tone.BAD, sectionSummary(Section.WEBSOCKETS, s.copy(webSockets = s.webSockets!!.copy(handlerErrors = 1))).tone)
    }

    @Test
    fun `plurals`() {
        assertEquals("1 request", plural(1, "request"))
        assertEquals("0 requests", plural(0, "request"))
        assertEquals("2 dependencies", plural(2, "dependency", "dependencies"))
    }
}
