package io.github.darkryh.katalyst.events.bus

import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.events.DomainEvent
import io.github.darkryh.katalyst.events.EventHandler
import io.github.darkryh.katalyst.events.bus.EventHandlingMode.ASYNC_AFTER_COMMIT
import io.github.darkryh.katalyst.events.bus.EventHandlingMode.SYNC_BEFORE_COMMIT
import io.github.darkryh.katalyst.events.bus.adapter.EventsTransactionAdapter
import io.github.darkryh.katalyst.events.bus.deduplication.EventDeduplicationStore
import io.github.darkryh.katalyst.events.bus.deduplication.InMemoryEventDeduplicationStore
import io.github.darkryh.katalyst.events.bus.exception.EventPublishingException
import io.github.darkryh.katalyst.events.bus.validation.DefaultEventPublishingValidator
import io.github.darkryh.katalyst.events.bus.validation.EventPublishingResult
import io.github.darkryh.katalyst.events.bus.validation.EventPublishingValidationException
import io.github.darkryh.katalyst.events.bus.validation.EventPublishingValidator
import io.github.darkryh.katalyst.testing.database.TestDialect
import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapter
import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapterException
import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapterRegistry
import io.github.darkryh.katalyst.transactions.config.TransactionConfig
import io.github.darkryh.katalyst.transactions.context.TransactionEventContext
import io.github.darkryh.katalyst.transactions.exception.TransactionTimeoutException
import io.github.darkryh.katalyst.transactions.hooks.TransactionPhase
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import io.github.darkryh.katalyst.transactions.sideeffects.SideEffectHandlingMode
import io.github.darkryh.katalyst.transactions.sideeffects.SideEffectResult
import io.github.darkryh.katalyst.transactions.sideeffects.TransactionalSideEffect
import io.github.darkryh.katalyst.transactions.sideeffects.TransactionalSideEffectAdapter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.SQLException
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class NestedEventsH2Test : NestedEventsDatabaseTest(null)
class NestedEventsPostgresTest : NestedEventsDatabaseTest(TestDialect.POSTGRES)
class NestedEventsMysqlTest : NestedEventsDatabaseTest(TestDialect.MYSQL)
class NestedEventsMariaDbTest : NestedEventsDatabaseTest(TestDialect.MARIADB)

abstract class NestedEventsDatabaseTest(private val dialect: TestDialect?) {
    @Test
    fun `service retries the complete operation and delivers only committed events`() = withDatabase {
        val service = object : Service {
            override val transactionManager = manager
        }
        val nested = object : Service {
            override val transactionManager = manager
        }
        configure<A>(ASYNC_AFTER_COMMIT)
        on<A> { event ->
            assertNull(currentCoroutineContext()[TransactionEventContext])
            assertEquals(listOf(0), rows())
            manager.transaction { record(event) }
        }
        var attempts = 0
        service.transaction {
            attempts++
            val root = this
            write(0)
            nested.transaction {
                assertTrue(root === this)
                injectedBus.publish(A(attempts))
                if (attempts == 1) throw SQLException("deadlock", "40P01")
            }
        }
        assertEquals(2, attempts)
        assertDeliveryAndRows(listOf(2))
        assertEquals(1, store.getPublishedCount())
    }

    @Test
    fun `one synchronous child writes in the same transaction`() =
        assertModes(listOf(SYNC_BEFORE_COMMIT, SYNC_BEFORE_COMMIT))

    @Test
    fun `synchronous parent defers its asynchronous child`() =
        assertModes(listOf(SYNC_BEFORE_COMMIT, ASYNC_AFTER_COMMIT))

    @Test
    fun `asynchronous parent publishes its synchronous child after commit`() =
        assertModes(listOf(ASYNC_AFTER_COMMIT, SYNC_BEFORE_COMMIT))

    @Test
    fun `asynchronous parent publishes its asynchronous child after commit`() =
        assertModes(listOf(ASYNC_AFTER_COMMIT, ASYNC_AFTER_COMMIT))

    @Test
    fun `synchronous grandchild of an asynchronous event runs after commit`() =
        assertModes(listOf(SYNC_BEFORE_COMMIT, ASYNC_AFTER_COMMIT, SYNC_BEFORE_COMMIT))

    private fun assertModes(modes: List<EventHandlingMode>) = withDatabase {
        configure<A>(modes[0])
        configure<B>(modes[1])
        val firstAsync = modes.indexOf(ASYNC_AFTER_COMMIT).let { if (it < 0) modes.size else it }
        suspend fun handle(step: Step, child: Step?) {
            if (step.id - 1 < firstAsync) {
                assertNotNull(currentCoroutineContext()[TransactionEventContext])
                record(step)
            } else {
                assertNull(currentCoroutineContext()[TransactionEventContext])
                assertEquals((0 until step.id).toList(), rows())
                manager.transaction { record(step) }
            }
            if (child != null) injectedBus.publish(child)
        }
        on<A> { handle(it, B(2)) }
        on<B> { handle(it, if (modes.size == 3) C(3) else null) }
        on<C> { handle(it, null) }
        beforeCommit(priority = 0) {
            // The independent row query in an after-commit handler checks the actual JDBC boundary.
            // This phase probe also checks that no async handler has started.
            if (currentCoroutineContext()[TransactionEventContext] === publishingContext) {
                assertEquals((1..firstAsync).toList(), delivered)
            }
        }

        publish(A(1))

        assertDeliveryAndRows((1..modes.size).toList())
    }

    @Test
    fun `five waves preserve chain order and commit every write`() = withDatabase {
        on<A> {
            record(it)
            injectedBus.publish(B(2))
        }
        on<B> {
            record(it)
            injectedBus.publish(C(3))
        }
        on<C> {
            record(it)
            injectedBus.publish(D(4))
        }
        on<D> {
            record(it)
            injectedBus.publish(E(5))
        }
        on<E> { record(it) }

        publish(A(1))

        assertDeliveryAndRows(listOf(1, 2, 3, 4, 5))
    }

    @Test
    fun `fan-out and diamond preserve FIFO across waves and deduplicate the shared leaf`() = withDatabase {
        on<A> {
            record(it)
            injectedBus.publish(B(3))
            injectedBus.publish(C(4))
            injectedBus.publish(D(5))
        }
        on<B> {
            record(it)
            injectedBus.publish(E(6))
        }
        on<C> {
            record(it)
            injectedBus.publish(E(6))
        }
        on<D> {
            record(it)
            injectedBus.publish(E(7))
        }
        on<E> { record(it) }

        publish(A(1), B(2))

        assertDeliveryAndRows(listOf(1, 2, 3, 4, 5, 6, 7))
    }

    @Test
    fun `every handler publishes children in handler registration order`() = withDatabase {
        on<A> {
            record(it)
            injectedBus.publish(B(4))
        }
        on<A> {
            record(B(2))
            injectedBus.publish(B(5))
        }
        on<A> {
            record(B(3))
            injectedBus.publish(B(6))
        }
        on<B> {
            record(it)
            injectedBus.publish(C(it.id + 3))
        }
        on<C> { record(it) }

        publish(A(1))

        assertDeliveryAndRows((1..9).toList())
    }

    @Test
    fun `joined transactions and nested coroutines keep the publishing context`() = withDatabase {
        on<A> {
            record(it)
            manager.transaction { injectedBus.publish(B(2)) }
            coroutineScope { async { injectedBus.publish(C(3)) }.await() }
            withContext(CoroutineName("nested handler")) { injectedBus.publish(D(4)) }
        }
        on<B> { record(it) }
        on<C> { record(it) }
        on<D> { record(it) }

        publish(A(1))

        assertDeliveryAndRows(listOf(1, 2, 3, 4))
    }

    @Test
    fun `strict grandchild failure rolls back writes and drops queued async children`() = withDatabase {
        configure<D>(ASYNC_AFTER_COMMIT)
        on<A> {
            record(it)
            injectedBus.publish(B(2))
            injectedBus.publish(D(10))
        }
        on<B> {
            record(it)
            injectedBus.publish(C(3))
            injectedBus.publish(D(11))
        }
        on<C> {
            record(it)
            error("grandchild failed")
        }
        on<D> { delivered += it.id }

        val failure = assertFailsWith<Exception> { publish(A(1)) }

        assertEquals("grandchild failed", publishingFailure(failure).failures.single().exception.message)
        assertEquals(listOf(1, 2, 3), delivered)
        assertEquals(emptyList(), rows())
        assertEquals(0, store.getPublishedCount())
    }

    @Test
    fun `tolerated mid-chain failure drops only that handler's publications`() = withDatabase {
        configure<B>(failOnError = false)
        configure<D>(ASYNC_AFTER_COMMIT)
        on<A> {
            record(it)
            injectedBus.publish(B(2))
            injectedBus.publish(C(6))
        }
        on<B> {
            record(it)
            injectedBus.publish(E(7))
        }
        on<B> {
            write(3)
            injectedBus.publish(E(8))
            injectedBus.publish(D(9))
            error("tolerated failure")
        }
        on<B> {
            record(B(4))
            injectedBus.publish(E(10))
        }
        on<C> { record(it) }
        on<D> { delivered += it.id }
        on<E> { record(it) }

        publish(A(1))

        assertDeliveryAndRows(listOf(1, 2, 4, 6, 7, 10))
        assertEquals(false, store.isEventPublished(B(2).eventId))
    }

    @Test
    fun `tolerated parent failure drops its own children and preserves its sibling's children`() = withDatabase {
        configure<A>(failOnError = false)
        on<A> {
            write(it.id)
            injectedBus.publish(B(2))
            error("parent rejected")
        }
        on<A> {
            record(A(3))
            injectedBus.publish(B(4))
        }
        on<B> { record(it) }

        publish(A(1))

        assertDeliveryAndRows(listOf(3, 4))
    }

    @Test
    fun `strict nested timeout rolls back the transaction`() = assertNestedTimeout(strict = true)

    @Test
    fun `tolerated nested timeout preserves siblings and their children`() = assertNestedTimeout(strict = false)

    private fun assertNestedTimeout(strict: Boolean) = withDatabase {
        // The limit also counts real time, so it leaves room for slow SQL. The delay is virtual.
        configure<B>(failOnError = strict, timeoutMs = 5_000)
        on<A> {
            record(it)
            injectedBus.publish(B(2))
        }
        on<B> {
            write(it.id)
            injectedBus.publish(C(3))
            delay(10_000)
        }
        on<B> {
            record(B(4))
            injectedBus.publish(C(5))
        }
        on<C> { record(it) }

        if (strict) {
            val failure = assertFailsWith<Exception> { publish(A(1)) }
            assertIs<TimeoutException>(publishingFailure(failure).failures.single().exception)
            assertEquals(listOf(1, 4), delivered)
            assertEquals(emptyList(), rows())
        } else {
            publish(A(1))
            assertDeliveryAndRows(listOf(1, 4, 5))
        }
    }

    @Test
    fun `custom validation rejects a nested event before its handler can run`() = withDatabase(
        validation = { event -> if (event == B(2)) EventPublishingResult(false, error = "rejected child") else null },
    ) {
        on<A> {
            record(it)
            injectedBus.publish(B(2))
        }
        on<B> { record(it) }

        val failure = assertFailsWith<Exception> { publish(A(1)) }

        assertEquals(B(2), validationFailure(failure).event)
        assertEquals(listOf(1), delivered)
        assertEquals(emptyList(), rows())
    }

    @Test
    fun `unhandled nested event fails validation just like an unhandled body event`() = withDatabase {
        on<A> {
            record(it)
            injectedBus.publish(B(2))
        }
        val bodyFailure = assertFailsWith<Exception> { publish(B(2)) }
        val nestedFailure = assertFailsWith<Exception> { publish(A(1)) }

        assertEquals(validationFailure(bodyFailure).message, validationFailure(nestedFailure).message)
        assertEquals(listOf(1), delivered)
        assertEquals(emptyList(), rows())
    }

    @Test
    fun `staged IDs span waves and the dedup store sees committed rows for every mark`() = withDatabase {
        val duplicate = A(1)
        val marks = mutableListOf<Pair<String, List<Int>>>()
        onMark = { id -> marks += id to rows() }
        on<A> {
            record(it)
            injectedBus.publish(B(2))
            injectedBus.publish(B(3))
        }
        on<B> {
            record(it)
            injectedBus.publish(duplicate)
        }
        beforeCommit(priority = 0) { assertEquals(0, store.getPublishedCount()) }

        publish(duplicate)

        assertDeliveryAndRows(listOf(1, 2, 3))
        assertEquals(listOf("1", "2", "3").map { it to listOf(0, 1, 2, 3) }, marks)
    }

    @Test
    fun `one-type cycle with new IDs rolls back without replay`() = withDatabase {
        configure<A>(failOnError = false)
        on<A> {
            record(it)
            injectedBus.publish(A(it.id + 1))
        }
        assertCycle("A")
    }

    @Test
    fun `two-type cycle rolls back without replay`() = withDatabase {
        on<A> {
            record(it)
            injectedBus.publish(B(it.id + 1))
        }
        on<B> {
            record(it)
            injectedBus.publish(A(it.id + 1))
        }
        assertCycle("A")
    }

    @Test
    fun `events from a late adapter share the original wave limit`() = withDatabase {
        on<A> {
            record(it)
            if (it.id < 100) injectedBus.publish(A(it.id + 1))
        }
        var adapterRuns = 0
        beforeCommit(priority = 0) {
            if (++adapterRuns == 1) injectedBus.publish(B(101))
        }
        on<B> { record(it) }

        assertCycle("B")

        assertEquals(2, adapterRuns) // One call during each of the two transactions.
    }

    private suspend fun Fixture.assertCycle(nextType: String) {
        var attempts = 0
        val failure = assertFailsWith<Exception> {
            manager.transaction {
                attempts++
                write(0)
                injectedBus.publish(A(1))
            }
        }
        val message = generateSequence<Throwable>(failure) { it.cause }.last().message.orEmpty()
        assertTrue(message.contains("100 waves"), message)
        assertTrue(message.contains("still being published: $nextType"), message)
        assertTrue(message.contains("publishing in a cycle"), message)
        assertEquals(1, attempts)
        assertEquals((1..100).toList(), delivered)
        assertEquals(emptyList(), rows())
        assertEquals(0, store.getPublishedCount())

        on<E> { record(it) }
        publish(E(102))
        assertEquals(listOf(0, 102), rows())
        assertEquals(102, delivered.last())
    }

    @Test
    fun `one hundred waves commit and one hundred and one roll back`() = withDatabase {
        var chainEnd = 100
        on<A> {
            record(it)
            if (it.id < chainEnd) injectedBus.publish(A(it.id + 1))
        }

        publish(A(1))
        assertDeliveryAndRows((1..100).toList())

        chainEnd = 301
        assertFailsWith<Exception> { manager.transaction { injectedBus.publish(A(201)) } }
        assertEquals((1..100).toList() + (201..300).toList(), delivered)
        assertEquals((0..100).toList(), rows())
    }

    @Test
    fun `one wave accepts several thousand events`() = withDatabase {
        on<A> { record(it) }

        publish(*(1..3_000).map(::A).toTypedArray())

        assertDeliveryAndRows((1..3_000).toList())
    }

    @Test
    fun `a confirmed abort retries nested work and delivers each async event once`() = withDatabase {
        configure<D>(ASYNC_AFTER_COMMIT)
        on<A> {
            record(it)
            injectedBus.publish(B(2))
            injectedBus.publish(D(3))
        }
        on<B> {
            record(it)
            injectedBus.publish(D(4))
        }
        on<D> {
            assertEquals((0 until it.id).toList(), rows())
            manager.transaction { record(it) }
        }
        var attempts = 0
        beforeCommit(priority = 0) {
            if (currentCoroutineContext()[TransactionEventContext] === publishingContext) {
                if (++attempts == 1) throw SQLException("confirmed abort", "40001")
            }
        }

        publish(A(1))

        assertEquals(2, attempts)
        assertEquals(listOf(1, 2, 1, 2, 3, 4), delivered)
        assertEquals((0..4).toList(), rows())
        assertEquals(4, store.getPublishedCount())
    }

    @Test
    fun `outer transaction timeout cancels a tolerated nested handler`() = withDatabase {
        configure<B>(failOnError = false)
        on<A> {
            record(it)
            injectedBus.publish(B(2))
        }
        on<B> {
            record(it)
            awaitCancellation()
        }
        on<B> { record(B(3)) }

        assertFailsWith<TransactionTimeoutException> {
            publish(A(1), config = TransactionConfig(timeout = 250.milliseconds))
        }

        assertEquals(listOf(1, 2), delivered)
        assertEquals(emptyList(), rows())
    }

    @Test
    fun `caller cancellation during nested delivery rolls back and discards async work`() = withDatabase {
        configure<D>(ASYNC_AFTER_COMMIT)
        val entered = CompletableDeferred<Unit>()
        on<A> {
            record(it)
            injectedBus.publish(B(2))
            injectedBus.publish(D(3))
        }
        on<B> {
            record(it)
            entered.complete(Unit)
            awaitCancellation()
        }
        on<D> { delivered += it.id }

        coroutineScope {
            val tx = async { publish(A(1)) }
            select<Unit> {
                entered.onAwait { tx.cancelAndJoin() }
                tx.onAwait { error("Transaction finished before nested handler entered") }
            }
        }

        assertEquals(listOf(1, 2), delivered)
        assertEquals(emptyList(), rows())
    }

    @Test
    fun `interceptors and events flow observe nested delivery in FIFO order`() {
        val intercepted = mutableListOf<Pair<String, String>>()
        val interceptor = object : EventBusInterceptor {
            override suspend fun beforePublish(event: DomainEvent): InterceptResult {
                intercepted += "before" to event.eventId
                return InterceptResult.Continue
            }

            override suspend fun afterPublish(event: DomainEvent, result: PublishResult) {
                intercepted += "after" to event.eventId
            }
        }
        withDatabase(interceptors = listOf(interceptor)) {
            on<A> {
                record(it)
                injectedBus.publish(B(2))
            }
            on<B> { record(it) }

            val observed = coroutineScope {
                val collector = async(start = CoroutineStart.UNDISPATCHED) {
                    injectedBus.events().take(2).toList()
                }
                publish(A(1))
                try {
                    assertDeliveryAndRows(listOf(1, 2))
                    collector.await()
                } finally {
                    collector.cancel()
                }
            }
            assertEquals(listOf(A(1), B(2)), observed)
            assertEquals(listOf("before" to "1", "after" to "1", "before" to "2", "after" to "2"), intercepted)
        }
    }

    @Test
    fun `handler publishing outside a transaction delivers its child before returning`() = withDatabase {
        on<A> {
            assertNull(currentCoroutineContext()[TransactionEventContext])
            manager.transaction { record(it) }
            injectedBus.publish(B(2))
            assertEquals(listOf(1, 2), rows())
        }
        on<B> { manager.transaction { record(it) } }

        injectedBus.publish(A(1))

        assertEquals(listOf(1, 2), delivered)
        assertEquals(listOf(1, 2), rows())
    }

    @Test
    fun `higher priority custom adapter publishes before the events adapter`() = assertPublisher(priority = 10)

    @Test
    fun `lower priority custom adapter publishes before commit without rerunning other adapters`() =
        assertPublisher(priority = 0)

    @Test
    fun `higher priority side effect keeps events it publishes`() = assertPublisher(priority = 10, sideEffect = true)

    @Test
    fun `lower priority side effect keeps events it publishes`() = assertPublisher(priority = 0, sideEffect = true)

    @Test
    fun `late event failures are reported like any other before-commit failure`() = withDatabase {
        beforeCommit(priority = 0) { injectedBus.publish(B(2)) }
        on<A> { error("handler failed") }
        on<B> { error("handler failed") }

        val late = assertFailsWith<TransactionAdapterException> { publish() }
        registry.getAdapters().filter { it.priority() == 0 }.forEach(registry::unregister)
        val ordinary = assertFailsWith<TransactionAdapterException> { publish(A(1)) }

        assertEquals(ordinary.message, late.message)
        assertEquals(ordinary.cause!!::class, late.cause!!::class)
        assertEquals(emptyList(), rows())
    }

    @Test
    fun `unrelated side effect leaves ordinary events for their handlers`() = withDatabase {
        sideEffects { listOf(effect("cache") { }) }
        on<A> { record(it) }

        publish(A(1))

        assertDeliveryAndRows(listOf(1))
    }

    @Test
    fun `side effect that stands for an event replaces its delivery`() = withDatabase {
        sideEffects { context -> context.getPendingEvents().filterIsInstance<A>().map { EventSideEffect(it, bus) } }
        on<A> {
            record(it)
            injectedBus.publish(B(3))
        }
        on<B> { record(it) }

        publish(A(1), B(2))

        assertDeliveryAndRows(listOf(1, 2, 3))
    }

    @Test
    fun `dedup store failures after commit do not abandon the remaining events`() = withDatabase {
        configure<D>(ASYNC_AFTER_COMMIT)
        onMark = { if (it == "1") error("mark failed") }
        onClaim = { if (it == "2") error("claim failed") }
        on<A> { record(it) }
        on<D> { event -> manager.transaction { record(event) } }

        publish(A(1), D(2), D(3))

        assertDeliveryAndRows(listOf(1, 3))
    }

    @Test
    fun `late adapter events share validation and staged IDs and can defer async work`() {
        val validated = mutableListOf<String>()
        withDatabase(validation = { event ->
            validated += event.eventId
            null
        }) {
            val root = A(1)
            configure<B>(ASYNC_AFTER_COMMIT)
            on<A> { record(it) }
            on<B> {
                assertEquals(listOf(0, 1), rows())
                manager.transaction { record(it) }
            }
            beforeCommit(priority = 0) {
                if (currentCoroutineContext()[TransactionEventContext] === publishingContext) {
                    injectedBus.publish(root)
                    injectedBus.publish(B(2))
                }
            }

            publish(root)

            assertDeliveryAndRows(listOf(1, 2))
            assertEquals(listOf("1", "1", "2"), validated)
        }
    }

    private fun assertPublisher(priority: Int, sideEffect: Boolean = false) = withDatabase {
        var runs = 0
        val emit: suspend () -> Unit = {
            runs++
            injectedBus.publish(B(2))
        }
        if (sideEffect) {
            sideEffects(priority) { listOf(effect("publish child") { emit() }) }
        } else {
            beforeCommit(priority = priority) { emit() }
        }
        on<B> {
            record(it)
            injectedBus.publish(C(3))
        }
        on<C> { record(it) }

        publish()

        assertEquals(1, runs)
        assertDeliveryAndRows(listOf(2, 3))
    }

    @Test
    fun `two overlapping transactions keep nested events in their own contexts`() = withDatabase {
        val reached = mapOf(1 to CompletableDeferred<Unit>(), 3 to CompletableDeferred<Unit>())
        val contexts = mutableMapOf<Int, TransactionEventContext>()
        on<A> {
            record(it)
            contexts[it.id] = checkNotNull(currentCoroutineContext()[TransactionEventContext])
            injectedBus.publish(B(it.id + 1))
            reached.getValue(it.id).complete(Unit)
            reached.getValue(4 - it.id).await()
        }
        on<B> {
            assertTrue(contexts.getValue(it.id - 1) === currentCoroutineContext()[TransactionEventContext])
            record(it)
        }

        coroutineScope {
            val first = async { manager.transaction { injectedBus.publish(A(1)) } }
            val second = async { manager.transaction { injectedBus.publish(A(3)) } }
            first.await()
            second.await()
        }

        assertEquals(listOf(1, 2, 3, 4), delivered.sorted())
        assertEquals(listOf(1, 2), delivered.filter { it <= 2 })
        assertEquals(listOf(3, 4), delivered.filter { it > 2 })
        assertEquals(listOf(1, 2, 3, 4), rows())
    }

    private fun withDatabase(
        interceptors: List<EventBusInterceptor> = emptyList(),
        validation: ((DomainEvent) -> EventPublishingResult?)? = null,
        test: suspend Fixture.() -> Unit,
    ) = withEventTestDatabase(dialect) { database, dispatcher ->
        Fixture(database, dispatcher, interceptors, validation).test()
    }

    private class Fixture(
        private val database: Database,
        dispatcher: CoroutineDispatcher,
        interceptors: List<EventBusInterceptor>,
        validation: ((DomainEvent) -> EventPublishingResult?)?,
    ) {
        val bus = ApplicationEventBus(dispatcher, interceptors)
        val injectedBus: EventBus = TransactionAwareEventBus(bus)
        val delivered = mutableListOf<Int>()
        var onMark: (String) -> Unit = {}
        var onClaim: (String) -> Unit = {}
        val store = RecordingStore(onMark = { onMark(it) }, onClaim = { onClaim(it) })
        val registry = TransactionAdapterRegistry().apply {
            val defaultValidator = DefaultEventPublishingValidator(bus::hasHandlers)
            val validator = object : EventPublishingValidator {
                override suspend fun validate(event: DomainEvent): EventPublishingResult =
                    validation?.invoke(event) ?: defaultValidator.validate(event)
            }
            register(EventsTransactionAdapter(bus, validator, store))
        }
        val manager = DatabaseTransactionManager(database, registry, jdbcDispatcher = dispatcher)
        var publishingContext: TransactionEventContext? = null

        inline fun <reified T : Step> configure(
            mode: EventHandlingMode = SYNC_BEFORE_COMMIT,
            failOnError: Boolean = true,
            timeoutMs: Long = 0,
        ) = bus.configureHandlers(EventHandlerConfig(T::class.qualifiedName!!, mode, timeoutMs, failOnError))

        inline fun <reified T : Step> on(crossinline handler: suspend (T) -> Unit) {
            injectedBus.register(object : EventHandler<T> {
                override val eventType = T::class
                override suspend fun handle(event: T) = handler(event)
            })
        }

        fun beforeCommit(priority: Int, action: suspend () -> Unit) {
            registry.register(object : TransactionAdapter {
                override fun name() = "before-commit publisher"
                override fun priority() = priority
                override fun isCritical() = true
                override suspend fun onPhase(phase: TransactionPhase, context: TransactionEventContext) {
                    if (phase == TransactionPhase.BEFORE_COMMIT) action()
                }
            })
        }

        fun sideEffects(priority: Int = 10, extract: (TransactionEventContext) -> List<TransactionalSideEffect<*>>) {
            registry.register(object : TransactionalSideEffectAdapter<Unit>("test side effect", priority) {
                override fun getSideEffectsFromContext(context: TransactionEventContext) = extract(context)
            })
        }

        fun effect(id: String, action: suspend () -> Unit) = object : TransactionalSideEffect<Unit> {
            override val sideEffectId = id
            override val handlingMode = SideEffectHandlingMode.SYNC_BEFORE_COMMIT
            override suspend fun execute(context: Unit): SideEffectResult {
                action()
                return SideEffectResult.Success()
            }
        }

        suspend fun publish(vararg events: Step, config: TransactionConfig? = null) = manager.transaction(config = config) {
            publishingContext = currentCoroutineContext()[TransactionEventContext]
            write(0)
            events.forEach { injectedBus.publish(it) }
        }

        fun write(id: Int) {
            TransactionManager.current().exec("INSERT INTO handler_writes VALUES ($id)")
        }

        fun record(event: Step) {
            delivered += event.id
            write(event.id)
        }

        fun rows(): List<Int> = transaction(database) {
            exec("SELECT id FROM handler_writes ORDER BY id") { result ->
                buildList { while (result.next()) add(result.getInt(1)) }
            }!!
        }

        fun assertDeliveryAndRows(expected: List<Int>) {
            assertEquals(expected, delivered, "handler delivery order")
            assertEquals(listOf(0) + expected.sorted(), rows(), "committed rows")
        }
    }

    private class RecordingStore(
        private val delegate: InMemoryEventDeduplicationStore = InMemoryEventDeduplicationStore(),
        private val onMark: (String) -> Unit,
        private val onClaim: (String) -> Unit,
    ) : EventDeduplicationStore by delegate {
        override suspend fun tryClaim(eventId: String): Boolean {
            onClaim(eventId)
            return delegate.tryClaim(eventId)
        }

        override suspend fun markAsPublished(eventId: String, publishedAtMillis: Long) {
            onMark(eventId)
            delegate.markAsPublished(eventId, publishedAtMillis)
        }
    }

    private sealed interface Step : DomainEvent {
        val id: Int
        override val eventId: String get() = id.toString()
    }

    private data class A(override val id: Int) : Step
    private data class B(override val id: Int) : Step
    private data class C(override val id: Int) : Step
    private data class D(override val id: Int) : Step
    private data class E(override val id: Int) : Step

    private fun publishingFailure(failure: Exception): EventPublishingException =
        generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<EventPublishingException>().first()

    private fun validationFailure(failure: Exception): EventPublishingValidationException =
        generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<EventPublishingValidationException>().first()
}
