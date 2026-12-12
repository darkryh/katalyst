package io.github.darkryh.katalyst.events.bus

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.darkryh.katalyst.transactions.context.TransactionEventContext
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NestedEventsPendingTest {
    private val bus = ApplicationEventBus()
    private val injectedBus: EventBus = TransactionAwareEventBus(bus)
    private val context = TransactionEventContext()
    private val logger = LoggerFactory.getLogger(javaClass) as Logger

    @Test
    fun `pending publisher logs failures and continues through nested waves`() = runTest {
        val delivered = mutableListOf<String>()
        bus.register(ConfigHandler { event ->
            delivered += event.eventId
            when (event.eventId) {
                "root" -> {
                    injectedBus.publish(ConfigEvent("child"))
                    error("root failed")
                }
                "child" -> injectedBus.publish(ConfigEvent("grandchild"))
            }
        })
        val logs = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(logs)
        try {
            withContext(context) {
                injectedBus.publish(ConfigEvent("root"))
                injectedBus.publish(ConfigEvent("sibling"))
                publishPendingEvents(bus, context, logger)
            }
            assertEquals(listOf("root", "sibling", "child", "grandchild"), delivered)
            assertFalse(context.hasPendingEvents())
            assertTrue(logs.list.any { it.formattedMessage.contains("Failed to publish pending event") })
        } finally {
            logger.detachAppender(logs)
            logs.stop()
        }
    }

    @Test
    fun `pending publisher logs a cycle and stops after one hundred waves`() = runTest {
        var delivered = 0
        bus.register(ConfigHandler {
            delivered++
            injectedBus.publish(ConfigEvent("again"))
        })
        val logs = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(logs)
        try {
            withContext(context) {
                injectedBus.publish(ConfigEvent("root"))
                publishPendingEvents(bus, context, logger)
            }
            assertEquals(100, delivered)
            assertFalse(context.hasPendingEvents())
            assertTrue(logs.list.any { it.formattedMessage.contains("publishing in a cycle") })
        } finally {
            logger.detachAppender(logs)
            logs.stop()
        }
    }
}
