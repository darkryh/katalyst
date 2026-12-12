package io.github.darkryh.katalyst.di.readiness

import io.github.darkryh.katalyst.core.lifecycle.ReadinessCheck
import io.github.darkryh.katalyst.core.lifecycle.ReadinessReport
import io.github.darkryh.katalyst.core.lifecycle.ReadinessState
import io.github.darkryh.katalyst.di.feature.katalystBeanModule
import io.github.darkryh.katalyst.di.lifecycle.LifecycleApplicationReadiness
import io.github.darkryh.katalyst.di.lifecycle.ReadinessConfig
import io.github.darkryh.katalyst.di.test.TestBeanEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReadinessConcurrencyTest {
    @Test
    fun `caller cancellation cancels a pending check`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val cleanedUp = CompletableDeferred<Unit>()
        val engine = TestBeanEngine()
        val readiness = LifecycleApplicationReadiness().apply { configure(ReadinessConfig(10_000)) }
        val container = engine.start(listOf(katalystBeanModule {
            single<ReadinessCheck> {
                ReadinessCheck {
                    try {
                        entered.complete(Unit)
                        awaitCancellation()
                    } finally {
                        cleanedUp.complete(Unit)
                    }
                }
            }
        }), allowOverrides = false)
        try {
            readiness.markReady(container)
            val probe = async { readiness.check() }
            try {
                withTimeout(5_000) { entered.await() }
            } finally {
                probe.cancelAndJoin()
            }
            assertTrue(cleanedUp.isCompleted)
            assertTrue(probe.isCancelled)
        } finally {
            engine.stop()
        }
    }

    @Test
    fun `completion of startup cannot leave stopping`() = runBlocking {
        val engine = TestBeanEngine()
        val container = engine.start(emptyList(), allowOverrides = false)
        try {
            val readiness = LifecycleApplicationReadiness()
            readiness.markStopping()
            readiness.markReady(container)
            assertEquals(ReadinessReport(ReadinessState.STOPPING), readiness.check())
        } finally {
            engine.stop()
        }
    }
}
