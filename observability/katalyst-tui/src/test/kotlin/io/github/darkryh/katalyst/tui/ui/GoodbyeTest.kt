package io.github.darkryh.katalyst.tui.ui

import androidx.compose.runtime.CompositionLocalProvider
import io.github.darkryh.dispatch.runtime.ExitPromptState
import io.github.darkryh.dispatch.runtime.LocalExitPromptState
import io.github.darkryh.dispatch.theme.DispatchTheme
import io.github.darkryh.katalyst.telemetry.model.JobEntry
import io.github.darkryh.katalyst.telemetry.model.TelemetrySnapshot
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The summary printed when the inspector closes: plain words, honest tones, readable in any terminal. */
class GoodbyeTest {
    private val s = sampleSnapshot
    private val ranFiveMinutes = s.meta.startedAtEpochMs + 5 * 60_000 + 4_000

    @AfterTest
    fun reset() = SessionLedger.reset()

    private fun stopped(snapshot: TelemetrySnapshot = s, peak: Long = 0) =
        goodbyeOf(snapshot, SessionEnding.SERVER_STOPPED, peak, ranFiveMinutes)!!

    private fun line(goodbye: Goodbye, start: String) = goodbye.lines.single { it.text.startsWith(start) }

    @Test
    fun `a healthy run reads as a short list of what the server did`() {
        val bye = stopped(peak = 130L * 1024 * 1024)
        assertEquals("katalyst-example stopped after running for 5 min 4 s", bye.headline)
        assertEquals(Tone.OK, bye.tone)
        assertEquals(
            listOf(
                Goodbye.Line("Answered 10 web requests · none failed on the server · usually answered in 1 ms", Tone.OK),
                Goodbye.Line("Worked with the database 6 times · every one completed", Tone.OK),
                Goodbye.Line("Sent 1 event between parts of the app · all handled", Tone.OK),
                Goodbye.Line("Held 1 live connection (WebSockets)", Tone.OK),
                Goodbye.Line("Memory: 41 MB in use at the end, 130 MB at the busiest", Tone.INFO),
            ),
            bye.lines.map { if (it.text.startsWith("Answered")) it.copy(text = it.text.replace(Regex("in \\d+ ms"), "in 1 ms")) else it },
        )
        assertEquals("Goodbye — thanks for building with Katalyst.", bye.closing)
    }

    @Test
    fun `sections with nothing to report are left out`() {
        val bye = stopped()
        assertFalse(bye.lines.any { it.text.startsWith("Ran scheduled jobs") }, "the sample's jobs had not run yet")
        val quiet = stopped(s.copy(http = s.http!!.copy(totalRequests = 0), transactions = null, events = null, webSockets = null))
        assertEquals(listOf("No web requests came in", "Memory"), quiet.lines.map { it.text.substringBefore(":") })
    }

    @Test
    fun `server errors, undone saves, failed jobs and unheard events change the tone`() {
        val errors = stopped(s.copy(http = s.http!!.copy(statusClassCounts = mapOf("2xx" to 7L, "5xx" to 3L))))
        assertEquals(Tone.BAD, line(errors, "Answered").tone)
        assertTrue(line(errors, "Answered").text.contains("3 failed on the server"))
        assertEquals(Tone.BAD, errors.tone, "the headline takes the worst tone")

        // As the capturer reports it: failed = rolledBack + timedOut.
        val undone = stopped(s.copy(transactions = s.transactions!!.copy(rolledBack = 2, failed = 2)))
        assertEquals(
            Goodbye.Line("Worked with the database 8 times · 2 undone after an error, so nothing was left half-saved", Tone.WARN),
            line(undone, "Worked"),
        )
        assertEquals(Tone.WARN, undone.tone)
        assertEquals(
            Goodbye.Line("Worked with the database 7 times · 1 took too long and was cancelled", Tone.BAD),
            line(stopped(s.copy(transactions = s.transactions!!.copy(timedOut = 1, failed = 1))), "Worked"),
        )

        val job = s.scheduler!!.jobs.first()
        val jobs = s.scheduler!!.copy(jobs = listOf(job.copy(runCount = 12, failureCount = 1), job.copy(name = "b", runCount = 3)))
        assertEquals(Goodbye.Line("Ran scheduled jobs 15 times · 1 failed", Tone.BAD), line(stopped(s.copy(scheduler = jobs)), "Ran"))

        val dead = stopped(s.copy(events = s.events!!.copy(deadEvents = 1)))
        assertEquals(Goodbye.Line("Sent 1 event between parts of the app · 1 had nothing listening", Tone.WARN), line(dead, "Sent"))
    }

    @Test
    fun `closing only the inspector says the server is still serving, and where`() {
        val bye = goodbyeOf(s, SessionEnding.INSPECTOR_CLOSED, 0, ranFiveMinutes)!!
        assertEquals("Inspector closed — katalyst-example has been running for 5 min 4 s", bye.headline)
        assertEquals("It is still serving at http://localhost:8201. See you next time.", bye.closing)
    }

    @Test
    fun `nothing is printed when the inspector never saw a backend`() {
        assertNull(goodbyeOf(null, SessionEnding.SERVER_STOPPED))
    }

    @Test
    fun `the ledger keeps the last snapshot and the busiest memory`() {
        fun withHeap(mb: Long) = s.copy(health = s.health.copy(jvm = s.health.jvm!!.copy(heapUsedBytes = mb * 1024 * 1024)))
        SessionLedger.observe(withHeap(40))
        SessionLedger.observe(withHeap(120))
        SessionLedger.observe(withHeap(35))
        assertEquals(120L * 1024 * 1024, SessionLedger.peakHeapBytes)
        assertEquals(35L * 1024 * 1024, SessionLedger.last!!.health.jvm!!.heapUsedBytes)
    }

    @Test
    fun `rendered summary fits the terminal, keeps escape codes whole, and reads fine without colour`() {
        val bye = stopped(s.copy(http = s.http!!.copy(statusClassCounts = mapOf("5xx" to 1L))))
        listOf(60, 80, 120).forEach { width ->
            val coloured = renderGoodbye(bye, DispatchTheme.Dark, width)
            val plainLines = coloured.lines().map { it.replace(Rendered.ESCAPE, "") }
            plainLines.forEach { assertTrue(Rendered.cells(it) <= width, "$width: <$it>") }
            assertFalse(plainLines.any { '\u001B' in it }, "every escape sequence is complete")
            assertTrue(coloured.contains("\u001B[38;"), "headline and glyphs are coloured")
        }
        val plain = renderGoodbye(bye, theme = null, width = 100)
        assertFalse('\u001B' in plain)
        assertTrue(plain.contains("◆ katalyst-example stopped after running for 5 min 4 s"), plain)
        assertTrue(plain.contains("    ✗ Answered 10 web requests · 1 failed on the server"), plain)
    }

    @Test
    fun `on a terminal the dashboard is cleared so only the summary is left on screen`() {
        val bye = stopped()
        val out = goodbyeOutput(bye, interactive = true, width = 100)
        assertTrue(out.startsWith("\u001B[H\u001B[2J"), "clears the visible screen first")
        assertFalse(out.contains("\u001B[3J"), "scrollback is kept")
        assertTrue(out.replace(Rendered.ESCAPE, "").contains("◆ katalyst-example stopped"))
        val piped = goodbyeOutput(bye, interactive = false, width = 100)
        assertFalse('\u001B' in piped, "plain output never clears anything")
    }

    @Test
    fun `durations read naturally`() {
        assertEquals("45 s", formatDuration(45_000))
        assertEquals("12 min 4 s", formatDuration(724_000))
        assertEquals("3 h 2 min", formatDuration(10_920_000))
        assertEquals("1 day 4 h", formatDuration(100_800_000))
        assertEquals("2 days 0 h", formatDuration(172_800_000))
    }

    @Test
    fun `the first Ctrl+C says a second one is needed, and what it will do`() {
        val armed = ExitPromptState().apply { isArmed = true }
        val footer = render(100, 42) {
            CompositionLocalProvider(LocalExitPromptState provides armed) { SubFooter(attachedState(), DispatchTheme.Dark) }
        }.text.single()
        assertTrue(footer.startsWith("Press Ctrl+C again to close the inspector"), footer)
        assertEquals("Press Ctrl+C again to stop the server and quit", exitConfirmHint(embedded = true))
    }
}
