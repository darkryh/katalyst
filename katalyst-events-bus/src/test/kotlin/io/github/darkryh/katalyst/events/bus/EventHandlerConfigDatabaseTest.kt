package io.github.darkryh.katalyst.events.bus

import io.github.darkryh.katalyst.events.bus.adapter.EventsTransactionAdapter
import io.github.darkryh.katalyst.events.bus.deduplication.InMemoryEventDeduplicationStore
import io.github.darkryh.katalyst.events.bus.exception.EventPublishingException
import io.github.darkryh.katalyst.testing.database.TestDatabase
import io.github.darkryh.katalyst.testing.database.TestDialect
import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapter
import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapterRegistry
import io.github.darkryh.katalyst.transactions.config.TransactionConfig
import io.github.darkryh.katalyst.transactions.context.TransactionEventContext
import io.github.darkryh.katalyst.transactions.exception.TransactionTimeoutException
import io.github.darkryh.katalyst.transactions.hooks.TransactionPhase
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.UUID
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class EventHandlerConfigH2Test : EventHandlerConfigDatabaseTest(null)
class EventHandlerConfigPostgresTest : EventHandlerConfigDatabaseTest(TestDialect.POSTGRES)
class EventHandlerConfigMysqlTest : EventHandlerConfigDatabaseTest(TestDialect.MYSQL)
class EventHandlerConfigMariaDbTest : EventHandlerConfigDatabaseTest(TestDialect.MARIADB)

abstract class EventHandlerConfigDatabaseTest(private val dialect: TestDialect?) {
    @Test
    fun `tolerated SQL failure rolls back only its handler and leaves earlier queued work`() = withDatabase {
        val owner = Any()
        val seenDeferred = mutableListOf<Any>()
        registry.register(object : TransactionAdapter {
            override fun name() = "Deferred observer"
            override suspend fun onPhase(phase: TransactionPhase, context: TransactionEventContext) {
                if (phase == TransactionPhase.AFTER_COMMIT) seenDeferred.addAll(context.drainDeferred(owner))
            }
        })
        bus.configureHandlers(config())
        val rootEvent = ConfigEvent("root")
        val earlier = ConfigEvent("earlier")
        bus.register(ConfigHandler { event ->
            if (event != rootEvent) return@ConfigHandler
            write(2)
            context().queueEvent(earlier)
            context().defer(owner, "keep")
        })
        bus.register(ConfigHandler { event ->
            if (event != rootEvent) return@ConfigHandler
            write(3)
            context().queueEvent(ConfigEvent("discard"))
            context().defer(owner, "discard")
            write(1)
        })
        bus.register(ConfigHandler { event ->
            if (event == rootEvent) {
                assertEquals(listOf(earlier), context().getPendingEvents())
                write(4)
            } else {
                assertEquals(earlier, event)
                write(5)
            }
        })

        manager.transaction {
            write(1)
            injectedBus.publish(rootEvent)
        }

        assertEquals(listOf(1, 2, 4, 5), rows())
        assertEquals(listOf<Any>("keep"), seenDeferred)
    }

    @Test
    fun `default handler SQL failure rolls back all writes`() = withDatabase {
        bus.register(ConfigHandler {
            write(2)
            write(1)
        })
        bus.register(ConfigHandler { write(3) })
        val failure = assertFailsWith<Exception> { publish() }
        assertIs<EventPublishingException>(failure.cause)
        assertEquals(emptyList(), rows())
    }

    @Test
    fun `tolerated timeout rolls back its writes and deduplicates only within the transaction`() = withDatabase {
        val event = ConfigEvent("duplicate")
        var attempts = 0
        // The limit also counts real time, so it leaves room for slow SQL. The delay is virtual.
        bus.configureHandlers(config(timeoutMs = 5_000))
        bus.register(ConfigHandler {
            write(2)
            if (++attempts == 1) delay(10_000)
        })
        bus.register(ConfigHandler { if (attempts == 1) write(3) })

        manager.transaction {
            write(1)
            injectedBus.publish(event)
            injectedBus.publish(event)
        }

        assertEquals(listOf(1, 3), rows())
        assertEquals(1, attempts)
        assertFalse(store.isEventPublished(event.eventId))

        manager.transaction { injectedBus.publish(event) }

        assertEquals(2, attempts)
        assertEquals(listOf(1, 2, 3), rows())
        assertTrue(store.isEventPublished(event.eventId))
    }

    @Test
    fun `strict handler timeout rolls back and does not retry the transaction`() = withDatabase {
        var attempts = 0
        bus.configureHandlers(config(timeoutMs = 100, failOnError = true))
        bus.register(ConfigHandler {
            write(2)
            delay(200)
        })
        val failure = assertFailsWith<Exception> {
            manager.transaction {
                attempts++
                write(1)
                injectedBus.publish(ConfigEvent("strict"))
            }
        }
        assertIs<TimeoutException>(assertIs<EventPublishingException>(failure.cause).failures.single().exception)
        assertEquals(1, attempts)
        assertEquals(emptyList(), rows())
    }

    @Test
    fun `handler owned timeout is preserved inside a transaction`() = withDatabase {
        bus.configureHandlers(config(timeoutMs = 100, failOnError = true))
        bus.register(ConfigHandler {
            write(2)
            withTimeout(10) { delay(200) }
        })
        val failure = assertFailsWith<Exception> { publish() }
        assertIs<TimeoutCancellationException>(
            assertIs<EventPublishingException>(failure.cause).failures.single().exception,
        )
        assertEquals(emptyList(), rows())
    }

    @Test
    fun `outer transaction timeout stops tolerant handlers and rolls back`() = withDatabase {
        var nextRan = false
        bus.configureHandlers(config(timeoutMs = 1000))
        bus.register(ConfigHandler {
            write(2)
            delay(200)
        })
        bus.register(ConfigHandler { nextRan = true })
        assertFailsWith<TransactionTimeoutException> {
            manager.transaction(config = TransactionConfig(timeout = 100.milliseconds)) {
                write(1)
                injectedBus.publish(ConfigEvent("outer"))
            }
        }
        assertFalse(nextRan)
        assertEquals(emptyList(), rows())
    }

    private fun withDatabase(test: suspend Fixture.() -> Unit) =
        withEventTestDatabase(dialect) { database, dispatcher -> Fixture(database, dispatcher).test() }

    private class Fixture(private val database: Database, dispatcher: CoroutineDispatcher) {
        val bus = ApplicationEventBus()
        val injectedBus: EventBus = TransactionAwareEventBus(bus)
        val store = InMemoryEventDeduplicationStore()
        val registry = TransactionAdapterRegistry().apply { register(EventsTransactionAdapter(bus, deduplicationStore = store)) }
        val manager = DatabaseTransactionManager(database, registry, jdbcDispatcher = dispatcher)

        suspend fun publish() = manager.transaction {
            write(1)
            injectedBus.publish(ConfigEvent("root"))
        }

        suspend fun context() = checkNotNull(currentCoroutineContext()[TransactionEventContext])

        fun write(id: Int) = TransactionManager.current().exec("INSERT INTO handler_writes VALUES ($id)")

        fun rows(): List<Int> = transaction(database) {
            exec("SELECT id FROM handler_writes ORDER BY id") { result ->
                buildList { while (result.next()) add(result.getInt(1)) }
            }!!
        }
    }
}

internal fun withEventTestDatabase(
    dialect: TestDialect?,
    test: suspend (Database, CoroutineDispatcher) -> Unit,
) = runTest {
    val server = dialect?.let { TestDatabase.open(it) }
    server.use {
        val database = if (server == null) {
            Database.connect("jdbc:h2:mem:event_test_${UUID.randomUUID()};DB_CLOSE_DELAY=-1", "org.h2.Driver")
        } else {
            Database.connect(server.url, server.dialect.driver, server.user, server.password)
        }
        try {
            transaction(database) { exec("CREATE TABLE handler_writes (id INT PRIMARY KEY)") }
            test(database, StandardTestDispatcher(testScheduler))
        } finally {
            transaction(database) { exec("DROP TABLE IF EXISTS handler_writes") }
            TransactionManager.closeAndUnregister(database)
        }
    }
}
