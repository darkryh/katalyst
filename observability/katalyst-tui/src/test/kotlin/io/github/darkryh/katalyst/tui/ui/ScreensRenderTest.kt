package io.github.darkryh.katalyst.tui.ui

import androidx.compose.runtime.Composable
import io.github.darkryh.dispatch.theme.DispatchTheme
import io.github.darkryh.katalyst.telemetry.model.ConfigEntry
import io.github.darkryh.katalyst.telemetry.model.ConfigSnapshot
import io.github.darkryh.katalyst.telemetry.model.TelemetrySnapshot
import io.github.darkryh.katalyst.tui.ui.screens.BootScreen
import io.github.darkryh.katalyst.tui.ui.screens.ConfigScreen
import io.github.darkryh.katalyst.tui.ui.screens.EventsScreen
import io.github.darkryh.katalyst.tui.ui.screens.HttpScreen
import io.github.darkryh.katalyst.tui.ui.screens.MigrationsScreen
import io.github.darkryh.katalyst.tui.ui.screens.PersistenceScreen
import io.github.darkryh.katalyst.tui.ui.screens.SchedulerScreen
import io.github.darkryh.katalyst.tui.ui.screens.TransactionsScreen
import io.github.darkryh.katalyst.tui.ui.screens.WebSocketsScreen
import io.github.darkryh.katalyst.tui.ui.screens.WiringScreen
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Every section screen, drawn from a real snapshot at the terminal sizes people use. These are the
 * regressions users reported or a reviewer found: overflowing lines, frames taller than the screen
 * (Dispatch paints inline, so an overflow corrupts the display), lowercase labels, grey-only chips,
 * "not instrumented" placeholders, and broken escape codes.
 */
class ScreensRenderTest {
    private val sizes = listOf(100 to 42, 80 to 30, 140 to 45)
    private val theme = DispatchTheme.Dark

    private val screens: Map<String, @Composable (TelemetrySnapshot?) -> Unit> = mapOf(
        "Boot" to { s -> BootScreen(s, theme) {} },
        "Wiring" to { s -> WiringScreen(s, theme) {} },
        "HTTP" to { s -> HttpScreen(s, theme) {} },
        "Scheduler" to { s -> SchedulerScreen(s, theme) {} },
        "Persistence" to { s -> PersistenceScreen(s, theme) {} },
        "Transactions" to { s -> TransactionsScreen(s, theme) {} },
        "Migrations" to { s -> MigrationsScreen(s, theme) {} },
        "Events" to { s -> EventsScreen(s, theme) {} },
        "WebSockets" to { s -> WebSocketsScreen(s, theme) {} },
        "Config" to { s -> ConfigScreen(s, theme) {} },
    )

    private fun each(block: (String, Int, Int, Rendered) -> Unit) {
        screens.forEach { (section, screen) ->
            sizes.forEach { (w, h) -> block(section, w, h, render(w, h) { screen(sampleSnapshot) }) }
        }
    }

    @Test
    fun `every screen is covered`() {
        assertTrue(screens.size == 10)
    }

    @Test
    fun `no line is wider than the terminal`() = each { section, w, h, frame ->
        frame.widths.forEachIndexed { i, cells -> assertTrue(cells <= w, "$section ${w}x$h line $i is $cells cells:\n$frame") }
    }

    @Test
    fun `every screen fits the rows it is given`() = each { section, w, h, frame ->
        // The screen gets the terminal minus the one-line banner and the global chrome; the header
        // (title + chips) is part of what it draws.
        val budget = h - bannerRows(h) - 5
        assertTrue(frame.text.size <= budget, "$section ${w}x$h draws ${frame.text.size} rows, budget $budget:\n$frame")
    }

    @Test
    fun `the title is the plain section name with a capitalised tagline`() = each { section, w, h, frame ->
        val title = frame.text.first()
        assertTrue(title.startsWith("▍$section  "), "$section ${w}x$h: <$title>")
        val tagline = title.removePrefix("▍$section  ")
        assertTrue(tagline.isEmpty() || tagline.first().isUpperCase(), "$section tagline: <$tagline>")
    }

    @Test
    fun `stat chips are capitalised and coloured`() = each { section, w, h, frame ->
        val chips = frame.text[1].trim().split(Regex(" {2,}")).filter { it.isNotBlank() }
        chips.forEach { chip ->
            val word = chip.removePrefix("✓ ").removePrefix("⚠ ").removePrefix("✗ ")
            assertTrue(!word.first().isLowerCase(), "$section chip <$chip> starts lowercase")
        }
        assertTrue(frame.lines[1].contains("\u001B[48;"), "$section chips have a background fill")
    }

    @Test
    fun `nothing pretends a missing metric is zero`() = each { section, _, _, frame ->
        assertFalse(frame.contains("not instrumented"), "$section:\n$frame")
        assertFalse(frame.contains("shown as zero"), "$section:\n$frame")
    }

    @Test
    fun `no broken escape code reaches the screen`() = each { section, _, _, frame ->
        frame.text.forEach { line ->
            assertFalse('\u001B' in line, "$section: <$line>")
            assertFalse(Regex("[^\\w]0m( |$)").containsMatchIn(line), "$section: stray reset fragment in <$line>")
        }
    }

    @Test
    fun `detail labels read as sentences`() = each { section, _, _, frame ->
        frame.text.filter { it.startsWith("│") }.forEach { row ->
            val label = row.removePrefix("│").trimStart().takeWhile { !it.isWhitespace() }
            if (label.isNotEmpty() && label.first().isLetter() && !label.contains('.') && !label.contains('/')) {
                assertTrue(label.first().isUpperCase(), "$section: <$row>")
            }
        }
    }

    @Test
    fun `a rollback is counted once on the Transactions screen`() {
        // As the capturer reports it: 5 committed, 1 rolled back, failed = rolledBack + timedOut = 1.
        val tx = sampleSnapshot.transactions!!.copy(committed = 5, rolledBack = 1, timedOut = 0, failed = 1)
        val frame = render(100, 42) { TransactionsScreen(sampleSnapshot.copy(transactions = tx), theme) {} }
        assertTrue(frame.contains("5 of 6 committed"), frame.toString())
        assertFalse(frame.text[1].contains("Failed"), "the aggregate is not shown as a separate outcome: ${frame.text[1]}")
    }

    @Test
    fun `Config shows each external file status and the selected key origin within the row budget`() {
        val externalBase = "file:/etc/myapp/config-local/application.yaml"
        val externalProfile = "file:/etc/myapp/config-local/application-local.yaml"
        val config = ConfigSnapshot(
            filesLoaded = linkedMapOf(
                "application.yaml" to true,
                "application-local.yaml" to false,
                externalBase to false,
                externalProfile to true,
            ),
            totalKeys = 1,
            entries = listOf(ConfigEntry(key = "test.key", maskedValue = "local", provenance = externalProfile)),
        )
        val height = 30
        val frame = render(80, height) { ConfigScreen(sampleSnapshot.copy(config = config), theme) {} }

        assertTrue(frame.contains("✗ $externalBase"), frame.toString())
        assertTrue(frame.contains("✓ $externalProfile"), frame.toString())
        assertTrue(frame.text.any { it.contains("Source") && it.contains(externalProfile) }, frame.toString())
        assertTrue(frame.text.size <= height - bannerRows(height) - 5, frame.toString())
    }

    @Test
    fun `a missing section says so instead of crashing`() {
        screens.forEach { (section, screen) ->
            val frame = render(100, 42) { screen(null) }
            assertTrue(frame.text.isNotEmpty(), "$section")
        }
    }
}
