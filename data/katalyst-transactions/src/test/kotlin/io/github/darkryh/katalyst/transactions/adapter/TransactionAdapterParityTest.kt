package io.github.darkryh.katalyst.transactions.adapter

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.darkryh.katalyst.events.DomainEvent
import io.github.darkryh.katalyst.events.EventMetadata
import io.github.darkryh.katalyst.transactions.InternalTransactionApi
import io.github.darkryh.katalyst.transactions.config.RetryPolicy
import io.github.darkryh.katalyst.transactions.config.TransactionConfig
import io.github.darkryh.katalyst.transactions.context.TransactionEventContext
import io.github.darkryh.katalyst.transactions.context.TransactionSavepointException
import io.github.darkryh.katalyst.transactions.hooks.TransactionPhase
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.Database
import org.slf4j.LoggerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(InternalTransactionApi::class)
class TransactionAdapterParityTest {
    private val registry = TransactionAdapterRegistry()
    private val manager = DatabaseTransactionManager(
        Database.connect("jdbc:h2:mem:phase-parity", driver = "org.h2.Driver"),
        registry,
        TransactionConfig(retryPolicy = RetryPolicy(maxRetries = 0), phaseLoggingEnabled = false),
    )

    private fun register(
        name: String,
        priority: Int = 0,
        critical: Boolean = false,
        action: suspend (TransactionPhase, TransactionEventContext) -> Unit,
    ) {
        registry.register(object : TransactionAdapter {
            override fun name() = name
            override fun priority() = priority
            override fun isCritical() = critical
            override suspend fun onPhase(phase: TransactionPhase, context: TransactionEventContext) = action(phase, context)
        })
    }

    @Test
    fun `an empty context can receive its first event in an adapter and drain after the last`() = runBlocking {
        val event = object : DomainEvent {
            override fun getMetadata() = EventMetadata(eventType = "first")
        }
        val seen = mutableListOf<String>()
        register("last") { phase, context ->
            if (phase == TransactionPhase.BEFORE_COMMIT) {
                assertSame(event, context.getPendingEvents().single())
                seen.add("last")
            }
        }
        register("first", priority = 1) { phase, context ->
            if (phase == TransactionPhase.BEFORE_COMMIT) {
                seen.add("first")
                context.queueEvent(event)
                context.drainAgainBeforeCommit("first") { seen.add("drain") }
            }
        }
        manager.transaction { }
        assertEquals(listOf("first", "last", "drain"), seen)
    }

    @Test
    fun `manager and public report fail fast on the same adapter and preserve its cause`() = runBlocking {
        val order = mutableListOf<String>()
        val cause = IllegalStateException("critical")
        val validation = TransactionPhase.BEFORE_COMMIT_VALIDATION
        register("later") { phase, _ -> if (phase == validation) order.add("later") }
        register("critical", 1, critical = true) { phase, _ ->
            if (phase == validation) {
                order.add("critical")
                throw cause
            }
        }
        register("local", 2) { phase, _ ->
            if (phase == validation) {
                order.add("local")
                throw CancellationException("adapter only")
            }
        }
        val expected = assertFailsWith<TransactionAdapterException> {
            registry.executeAdapters(validation, TransactionEventContext(), failFast = true)
        }
        val actual = assertFailsWith<TransactionAdapterException> { manager.transaction { } }
        assertSame(cause, actual.cause)
        assertEquals(expected.message, actual.message)
        assertEquals(listOf("local", "critical", "local", "critical"), order)
    }

    @Test
    fun `savepoint and caller cancellation both stop a noncritical phase`() = runBlocking {
        val failure = TransactionSavepointException("cleanup", IllegalStateException())
        var calls = 0
        var followers = 0
        register("stop", 1) { phase, _ ->
            if (phase == TransactionPhase.AFTER_BEGIN) {
                if (++calls == 1) throw failure
                currentCoroutineContext().cancel()
                throw CancellationException("caller")
            }
        }
        register("later") { phase, _ -> if (phase == TransactionPhase.AFTER_BEGIN) followers++ }
        assertSame(failure, assertFailsWith<TransactionSavepointException> { manager.transaction { } })
        val child = launch { manager.transaction { } }
        child.join()
        assertTrue(child.isCancelled)
        assertEquals(2, calls)
        assertEquals(0, followers)
    }

    @Test
    fun `manager keeps registry messages at every level including failure when phase logs are off`() = runBlocking {
        val logger = LoggerFactory.getLogger(TransactionAdapterRegistry::class.java) as Logger
        val level = logger.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val phases = listOf(
            TransactionPhase.BEFORE_BEGIN, TransactionPhase.AFTER_BEGIN,
            TransactionPhase.BEFORE_COMMIT_VALIDATION, TransactionPhase.BEFORE_COMMIT, TransactionPhase.AFTER_COMMIT,
        )
        register("one") { phase, _ -> if (phase == TransactionPhase.AFTER_BEGIN) error("noncritical") }
        fun take() = appender.list.map {
            it.level to it.formattedMessage.replace(Regex("[0-9]+ms"), "#ms")
        }.also { appender.list.clear() }
        logger.addAppender(appender)
        try {
            for (enabled in listOf(false, true)) {
                for (severity in listOf(Level.ERROR, Level.WARN, Level.INFO, Level.DEBUG, Level.TRACE)) {
                    logger.level = severity
                    for (phase in phases) {
                        val report = registry.executeAdapters(phase, TransactionEventContext(), phaseLoggingEnabled = enabled)
                        assertEquals(phase != TransactionPhase.AFTER_BEGIN, report.results.single().success)
                    }
                    val messages = take()
                    assertEquals(1, messages.count { it.first == Level.ERROR && "noncritical" in it.second })
                    if (enabled && Level.DEBUG.isGreaterOrEqual(severity)) {
                        val summary = "Phase execution summary: Phase: AFTER_BEGIN | Total: 1 | Success: 0 | " +
                            "Failure: 1 | Critical: 0 | Duration: #ms"
                        assertTrue((Level.DEBUG to summary) in messages)
                    }
                    manager.transaction(config = TransactionConfig(phaseLoggingEnabled = enabled)) { }
                    assertEquals(messages, take(), "level=$severity enabled=$enabled")
                }
            }
        } finally {
            logger.detachAppender(appender)
            appender.stop()
            logger.level = level
        }
    }
}
