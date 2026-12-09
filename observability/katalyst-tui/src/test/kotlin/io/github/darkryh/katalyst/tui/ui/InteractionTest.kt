package io.github.darkryh.katalyst.tui.ui

import io.github.darkryh.dispatch.theme.DispatchTheme
import io.github.darkryh.katalyst.tui.ui.screens.HttpScreen
import io.github.darkryh.katalyst.tui.viewmodel.IDLE_POLL_MS
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Keyboard behaviour the reviewer and users tripped over. */
class InteractionTest {
    private var session: UiSession? = null

    @AfterTest
    fun close() = session?.close() ?: Unit

    @Test
    fun `Escape clears a typed filter first, and only then may leave the screen`() {
        val ui = UiSession(100, 42) { HttpScreen(sampleSnapshot, DispatchTheme.Dark) {} }.also { session = it }
        assertFalse(TableFilters.clearIfAny(), "nothing typed yet: Escape goes back")

        ui.type("me")
        val filtered = ui.frame()
        assertTrue(filtered.contains("/api/users/me"), filtered.toString())
        assertFalse(filtered.contains("/api/auth/login"), "the filter hides other routes:\n$filtered")

        assertTrue(TableFilters.clearIfAny(), "Escape is consumed by the filter")
        val cleared = ui.frame()
        assertTrue(cleared.contains("/api/auth/login"), "every route is back:\n$cleared")

        assertFalse(TableFilters.clearIfAny(), "the next Escape goes back")
    }

    @Test
    fun `the palette puts the command you are typing first`() {
        assertEquals("events", rankCommands("ev").first().data)
        assertEquals("http", rankCommands("ht").first().data)
        assertEquals("shutdown", rankCommands("sh").first().data)
        assertEquals("boot", rankCommands("").first().data, "empty input keeps the reading order")
        assertEquals(Section.entries.size + 3, rankCommands("").size)
    }

    @Test
    fun `the heap gauge measures against committed heap, not the far-off maximum`() {
        val state = attachedState()
        val jvm = state.snapshot!!.health.jvm!!
        val gauge = heapGauge(state)
        assertTrue(gauge.startsWith("Heap "), gauge)
        assertTrue(gauge.endsWith("${jvm.heapUsedBytes / 1048576}M of ${jvm.heapCommittedBytes / 1048576}M"), gauge)
        assertTrue(gauge.contains("█"), "the sample uses most of its committed heap, so the bar is not empty: $gauge")
    }

    @Test
    fun `an idle inspector keeps refreshing, slowly`() {
        assertEquals(5_000L, IDLE_POLL_MS)
        assertTrue("refreshing" in HIBERNATION_HINT && "frozen" !in HIBERNATION_HINT, HIBERNATION_HINT)
    }
}
