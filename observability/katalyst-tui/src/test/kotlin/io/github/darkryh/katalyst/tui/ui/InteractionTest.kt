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
    fun `the heap gauge spells its unit and measures against committed heap`() {
        val state = attachedState()
        val jvm = state.snapshot!!.health.jvm!!
        val gauge = heapGauge(state)
        assertTrue(gauge.startsWith("Heap "), gauge)
        assertTrue(gauge.endsWith("${formatBytes(jvm.heapUsedBytes)} of ${formatBytes(jvm.heapCommittedBytes)}"), gauge)
        assertTrue(Regex("\\d+(\\.\\d)? [KMG]B of \\d+(\\.\\d)? [KMG]B$").containsMatchIn(gauge), "units are written out: $gauge")
        assertTrue(gauge.contains("█"), "the sample uses most of its committed heap, so the bar is not empty: $gauge")
        assertEquals("Heap ${formatBytes(jvm.heapUsedBytes)} of ${formatBytes(jvm.heapCommittedBytes)}", heapGauge(state, showBar = false))
    }

    @Test
    fun `sizes read as B, KB, MB and GB`() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("512 B", formatBytes(512))
        assertEquals("1 KB", formatBytes(1024))
        assertEquals("1.5 KB", formatBytes(1536))
        assertEquals("34 MB", formatBytes(34L * 1024 * 1024 + 300_000))
        assertEquals("9.5 MB", formatBytes((9.5 * 1024 * 1024).toLong()))
        assertEquals("1.5 GB", formatBytes(1536L * 1024 * 1024))
    }

    @Test
    fun `footers fit an 80-column terminal without cutting the hint`() {
        // Worst realistic gauge without the bar: four-digit megabytes on both sides.
        val widest = "Heap 1023 MB of 1023 MB"
        assertTrue(HOME_FOOTER_HINT.length + widest.length <= 80, "${HOME_FOOTER_HINT.length + widest.length}")
        assertTrue(SUB_FOOTER_HINT.length + widest.length <= 80, "${SUB_FOOTER_HINT.length + widest.length}")

        val narrow = render(80, 30) { SubFooter(attachedState(), io.github.darkryh.dispatch.theme.DispatchTheme.Dark) }.text.single()
        assertTrue(narrow.startsWith(SUB_FOOTER_HINT) && narrow.contains("MB of") && "█" !in narrow, narrow)
        val wide = render(120, 40) { SubFooter(attachedState(), io.github.darkryh.dispatch.theme.DispatchTheme.Dark) }.text.single()
        assertTrue(wide.contains("█") && wide.contains("MB of"), wide)
    }

    @Test
    fun `an idle inspector keeps refreshing, slowly`() {
        assertEquals(5_000L, IDLE_POLL_MS)
        assertTrue("refreshing" in HIBERNATION_HINT && "frozen" !in HIBERNATION_HINT, HIBERNATION_HINT)
    }
}
