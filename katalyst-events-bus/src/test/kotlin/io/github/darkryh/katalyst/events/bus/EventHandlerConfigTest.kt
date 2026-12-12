package io.github.darkryh.katalyst.events.bus

import io.github.darkryh.katalyst.events.DomainEvent
import io.github.darkryh.katalyst.events.EventHandler
import io.github.darkryh.katalyst.events.bus.exception.EventPublishingException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EventHandlerConfigTest {
    @Test
    fun `negative handler limits are rejected`() {
        assertFailsWith<IllegalArgumentException> { config(timeoutMs = -1) }
    }

    @Test
    fun `limit is per handler and still reports failures outside transactions`() = runTest {
        val bus = ApplicationEventBus()
        bus.configureHandlers(config(timeoutMs = 100))
        repeat(2) { bus.register(ConfigHandler { delay(70) }) }
        bus.publish(ConfigEvent("success"))

        var finished = false
        bus.register(ConfigHandler {
            delay(200)
            finished = true
        })
        val failure = assertFailsWith<EventPublishingException> { bus.publish(ConfigEvent("failure")) }
        val timeout = assertIs<TimeoutException>(failure.failures.single().exception)
        assertTrue(timeout.message.orEmpty().contains("ConfigHandler"))
        assertTrue(timeout.message.orEmpty().contains("100"))
        assertEquals(false, finished)
    }

    @Test
    fun `blocking handler that returns late is timed out`() = runBlocking {
        val bus = ApplicationEventBus()
        bus.configureHandlers(config(timeoutMs = 10))
        var finished = false
        bus.register(ConfigHandler {
            Thread.sleep(40)
            finished = true
        })
        val failure = assertFailsWith<EventPublishingException> { bus.publish(ConfigEvent("blocking")) }
        assertIs<TimeoutException>(failure.failures.single().exception)
        assertTrue(finished)
    }

    @Test
    fun `async mode ignores the before commit limit`() = runTest {
        val bus = ApplicationEventBus(StandardTestDispatcher(testScheduler))
        bus.configureHandlers(config(timeoutMs = 10).copy(handlingMode = EventHandlingMode.ASYNC_AFTER_COMMIT))
        bus.register(ConfigHandler { delay(100) })
        bus.publish(ConfigEvent("async"))
    }

    @Test
    fun `handler owned timeout retains its exception`() = runTest {
        val bus = ApplicationEventBus()
        bus.configureHandlers(config(timeoutMs = 100))
        var innerTimeout: TimeoutCancellationException? = null
        bus.register(ConfigHandler {
            try {
                withTimeout(10) { delay(1000) }
            } catch (failure: TimeoutCancellationException) {
                innerTimeout = failure
                throw failure
            }
        })
        val failure = assertFailsWith<EventPublishingException> { bus.publish(ConfigEvent("own-timeout")) }
        val reported = assertIs<TimeoutCancellationException>(failure.failures.single().exception)
        assertEquals(innerTimeout?.message, reported.message)
    }
}

internal data class ConfigEvent(override val eventId: String) : DomainEvent

internal class ConfigHandler(private val action: suspend (ConfigEvent) -> Unit) : EventHandler<ConfigEvent> {
    override val eventType = ConfigEvent::class
    override suspend fun handle(event: ConfigEvent) = action(event)
}

internal fun config(timeoutMs: Long = 0, failOnError: Boolean = false) =
    EventHandlerConfig(ConfigEvent::class.qualifiedName!!, timeoutMs = timeoutMs, failOnHandlerError = failOnError)
