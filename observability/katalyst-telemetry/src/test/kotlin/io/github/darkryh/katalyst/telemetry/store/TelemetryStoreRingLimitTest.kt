package io.github.darkryh.katalyst.telemetry.store

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TelemetryStoreRingLimitTest {
    @Test
    fun `concurrent registration caps named rings and overflow never shares records`() {
        val store = TelemetryStore(TelemetryIdentity("test", 1, "test", 0, "127.0.0.1", 0))
        val executor = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val registrations = (0 until 256).map { index ->
                executor.submit {
                    check(start.await(5, TimeUnit.SECONDS))
                    store.ring<Int>("ring-$index", 1).add(index)
                }
            }
            start.countDown()
            registrations.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(64, store.snapshot().meta.ringOccupancy.size)

            val text = store.ring<String>("text", 2)
            val number = store.ring<Int>("number", 2)
            text.add("text")
            number.add(1)
            assertTrue(text.snapshot().isEmpty())
            assertTrue(number.snapshot().isEmpty())
            assertEquals(1L, text.droppedCount())
        } finally {
            executor.shutdownNow()
        }
    }
}
