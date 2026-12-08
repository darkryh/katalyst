package io.github.darkryh.katalyst.core.startup

import kotlin.test.Test
import kotlin.test.assertEquals

class StartupPhaseTimerTest {

    @Test
    fun `format renders one decimal and optional count`() {
        assertEquals(
            "katalyst-phase name=component-discovery ms=12.3 count=7",
            StartupPhaseTimer.format("component-discovery", 12_340_000L, 7),
        )
        assertEquals(
            "katalyst-phase name=katalyst-bootstrap ms=0.0",
            StartupPhaseTimer.format("katalyst-bootstrap", 10_000L),
        )
    }

    @Test
    fun `measure returns the block result and derives count`() {
        var counted = -1
        val result = StartupPhaseTimer.measure("x", count = { counted = it.size; it.size }) { listOf(1, 2, 3) }
        assertEquals(listOf(1, 2, 3), result)
        assertEquals(3, counted)
    }

    @Test
    fun `accumulator times blocks and resets on flush`() {
        val accumulator = PhaseAccumulator("instantiation")
        assertEquals(5, accumulator.time { 5 })
        accumulator.flush()
    }
}
