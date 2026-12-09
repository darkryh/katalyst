package io.github.darkryh.katalyst.tui.ui

import androidx.compose.runtime.Composable
import io.github.darkryh.dispatch.theme.DispatchTheme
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

    private val screens: Map<Section, @Composable (TelemetrySnapshot?) -> Unit> = mapOf(
        Section.BOOT to { s -> BootScreen(s, theme) {} },
        Section.WIRING to { s -> WiringScreen(s, theme) {} },
        Section.HTTP to { s -> HttpScreen(s, theme) {} },
        Section.SCHEDULER to { s -> SchedulerScreen(s, theme) {} },
        Section.PERSISTENCE to { s -> PersistenceScreen(s, theme) {} },
        Section.TRANSACTIONS to { s -> TransactionsScreen(s, theme) {} },
        Section.MIGRATIONS to { s -> MigrationsScreen(s, theme) {} },
        Section.EVENTS to { s -> EventsScreen(s, theme) {} },
        Section.WEBSOCKETS to { s -> WebSocketsScreen(s, theme) {} },
        Section.CONFIG to { s -> ConfigScreen(s, theme) {} },
    )

    private fun each(block: (Section, Int, Int, Rendered) -> Unit) {
        screens.forEach { (section, screen) ->
            sizes.forEach { (w, h) -> block(section, w, h, render(w, h) { screen(sampleSnapshot) }) }
        }
    }

    @Test
    fun `every screen is covered`() {
        assertTrue(screens.keys == Section.entries.toSet())
    }

    @Test
    fun `no line is wider than the terminal`() = each { section, w, h, frame ->
        frame.widths.forEachIndexed { i, cells -> assertTrue(cells <= w, "$section ${w}x$h line $i is $cells cells:\n$frame") }
    }

    @Test
    fun `every screen fits the rows it is given`() = each { section, w, h, frame ->
        // The screen gets the terminal minus the one-line banner and the global chrome; the header
        // (title + chips) is part of what it draws.
        val budget = h - SUB_SCREEN_BANNER_ROWS - 5
        assertTrue(frame.text.size <= budget, "$section ${w}x$h draws ${frame.text.size} rows, budget $budget:\n$frame")
    }

    @Test
    fun `the title carries the section glyph and a capitalised tagline`() = each { section, w, h, frame ->
        val title = frame.text.first()
        assertTrue(title.startsWith("▍${section.icon} ${section.title}  "), "$section ${w}x$h: <$title>")
        val tagline = title.removePrefix("▍${section.icon} ${section.title}  ")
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
    fun `a missing section says so instead of crashing`() {
        screens.forEach { (section, screen) ->
            val frame = render(100, 42) { screen(null) }
            assertTrue(frame.text.isNotEmpty(), "$section")
        }
    }
}
