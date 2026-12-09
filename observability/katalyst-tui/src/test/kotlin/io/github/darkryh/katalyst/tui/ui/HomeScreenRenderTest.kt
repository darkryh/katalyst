package io.github.darkryh.katalyst.tui.ui

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The main menu: ten centred tiles, arrows move, Enter opens, and it always fits the terminal. */
class HomeScreenRenderTest {
    private val titles = listOf(
        "Boot", "Wiring", "HTTP", "Scheduler", "Persistence",
        "Transactions", "Migrations", "Events", "WebSockets", "Config",
    )

    @BeforeTest
    fun startOnTheFirstTile() {
        HomeSelection.index = 0
    }

    @Test
    fun `every section has a tile, and no line is wider than the terminal`() {
        listOf(100 to 42, 80 to 30, 140 to 45).forEach { (w, h) ->
            val frame = render(w, h) { HomeScreen() }
            titles.forEach { title -> assertTrue(frame.text.any { ("│" in it || "║" in it) && it.contains(" $title ") }, "$title at ${w}x$h:\n$frame") }
            frame.widths.forEachIndexed { i, cells -> assertTrue(cells <= w, "${w}x$h line $i is $cells cells:\n$frame") }
        }
    }

    @Test
    fun `the grid fits the rows left around it`() {
        listOf(100 to 42, 80 to 30, 140 to 45, 80 to 24, 60 to 24, 40 to 20).forEach { (w, h) ->
            val frame = render(w, h) { HomeScreen() }
            frame.widths.forEach { assertTrue(it <= w, "${w}x$h:\n$frame") }
            val budget = h - bannerRows(h) - 9
            assertTrue(frame.text.size <= budget, "${w}x$h draws ${frame.text.size} rows, budget $budget:\n$frame")
        }
    }

    @Test
    fun `on a short terminal the menu scrolls so the selected tile stays visible`() {
        UiSession(60, 24) { HomeScreen() }.use { ui ->
            assertTrue(ui.frame().contains("Boot"))
            repeat(9) { ui.press("ArrowDown") }
            val frame = ui.frame()
            assertTrue(frame.text.any { "║" in it && "Config" in it }, "the last tile is selected and on screen:\n$frame")
            assertTrue(frame.text.size <= 24 - bannerRows(24) - 9, frame.toString())
        }
    }

    @Test
    fun `short terminals show no banner, tall ones the full logo`() {
        val short = render(230, 30) { KatalystBanner(io.github.darkryh.dispatch.theme.DispatchTheme.Dark) }
        assertTrue(short.text.all { it.isBlank() }, "no compact banner:\n$short")
        assertFalse(short.contains("K A T A L Y S T"))
        assertEquals(0, bannerRows(30))
        val tall = render(230, 42) { KatalystBanner(io.github.darkryh.dispatch.theme.DispatchTheme.Dark) }
        assertEquals(6, tall.text.count { it.isNotBlank() })
        assertEquals(6, bannerRows(42))
    }

    @Test
    fun `the selected tile has a double border and Enter opens its section`() {
        UiSession(100, 42) { HomeScreen() }.use { ui ->
            ui.press("ArrowRight")
            ui.press("ArrowRight")
            val frame = ui.frame()
            val selectedRow = frame.text.first { it.contains("║") && it.contains("HTTP") }
            assertTrue(selectedRow.contains("HTTP"), frame.toString())
            ui.press("Enter")
            assertEquals("HttpRoute", ui.navigated.single()::class.simpleName)
        }
    }
}
