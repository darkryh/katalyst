package io.github.darkryh.katalyst.events.bus

import io.github.darkryh.katalyst.events.DomainEvent
import io.github.darkryh.katalyst.events.EventHandler
import io.github.darkryh.katalyst.transactions.InternalTransactionApi
import io.github.darkryh.katalyst.transactions.context.TransactionEventContext
import io.github.darkryh.katalyst.transactions.context.getTransactionEventContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import org.slf4j.LoggerFactory
import kotlin.reflect.KClass

/**
 * Transaction-aware event bus that queues events for delivery in the appropriate commit phase.
 *
 * This wrapper around ApplicationEventBus ensures that:
 * - Events published during transaction execution are queued
 * - Queued events are published before or after commit according to their handling mode
 * - Queued events are discarded if transaction rolls back
 * - Application code remains unchanged
 *
 * **Architecture:**
 * ```
 * EventBus.publish(event)
 *     ↓
 * TransactionAwareEventBus.publish(event)
 *     ↓
 *     Is in TransactionContext?
 *     ├─ YES → Queue event
 *     └─ NO  → Publish immediately
 * ```
 *
 * **Example:**
 * ```kotlin
 * transactionManager.transaction {
 *     // Events published here are queued
 *     eventBus.publish(UserCreatedEvent(...))
 * }
 * // Queued events are delivered during commit processing
 * ```
 *
 * **Key Features:**
 * - Transparent to application code
 * - Automatic event deferral
 * - Proper error handling
 * - Detailed logging for debugging
 * - No manual event management needed
 *
 * @param delegate The ApplicationEventBus to delegate actual publishing to
 */
class TransactionAwareEventBus(
    private val delegate: ApplicationEventBus
) : EventBus {

    private val logger = LoggerFactory.getLogger(TransactionAwareEventBus::class.java)

    /**
     * Registers an event handler with the underlying event bus.
     *
     * @param handler The handler to register
     */
    override fun register(handler: EventHandler<out DomainEvent>) {
        delegate.register(handler)
    }

    override fun events(): SharedFlow<DomainEvent> = delegate.events()

    override fun <T : DomainEvent> eventsOf(eventType: KClass<T>): Flow<T> =
        delegate.eventsOf(eventType)

    /**
     * Publishes a domain event.
     *
     * If called within a transaction context (TransactionEventContext):
     * - Event is queued for later publication
     * - The event's handling mode determines when it is delivered
     *
     * If called outside a transaction context:
     * - Event is published immediately to all handlers
     * - Handler failures throw [io.github.darkryh.katalyst.events.bus.exception.EventPublishingException]
     *   regardless of [EventHandlerConfig.failOnHandlerError]
     *
     * @param event The event to publish
     */
    override suspend fun publish(event: DomainEvent) {
        val transactionContext = currentCoroutineContext().getTransactionEventContext()

        if (transactionContext != null) {
            // In transaction: queue the event for later publication
            logger.debug(
                "In transaction context, queueing event: {}",
                event.eventType()
            )
            transactionContext.queueEvent(event)
        } else {
            // Not in transaction: publish immediately
            logger.debug(
                "Not in transaction context, publishing event immediately: {}",
                event.eventType()
            )
            delegate.publish(event)
        }
    }
}

/**
 * Publishes pending events in FIFO waves, including events queued during delivery.
 * Individual publication failures are logged and delivery continues. Cancellation propagates.
 * If handlers keep publishing beyond the wave limit, the remaining wave is discarded and logged.
 *
 * @param eventBus The underlying ApplicationEventBus to publish with
 * @param context The TransactionEventContext containing queued events
 * @param logger The logger for recording publication details
 */
@OptIn(InternalTransactionApi::class)
suspend fun publishPendingEvents(
    eventBus: ApplicationEventBus,
    context: TransactionEventContext,
    logger: org.slf4j.Logger
) {
    var waves = 0
    while (true) {
        val wave = context.drainPendingEvents()
        if (wave.isEmpty()) return
        val events = wave.map { it.event }
        val limitError = eventWaveLimitError(++waves, events)
        if (limitError != null) {
            logger.error(limitError)
            return
        }
        for (event in events) {
            try {
                eventBus.publish(event)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to publish pending event {}: {}", event.eventType(), e.message, e)
            }
        }
    }
}

internal fun eventWaveLimitError(waves: Int, events: List<DomainEvent>): String? {
    if (waves <= MAX_EVENT_WAVES) return null
    val types = events.map { it.eventType() }.distinct().joinToString()
    return "Event publication exceeded $MAX_EVENT_WAVES waves. Event types still being published: $types. " +
        "Handlers are probably publishing in a cycle."
}

private const val MAX_EVENT_WAVES = 100
