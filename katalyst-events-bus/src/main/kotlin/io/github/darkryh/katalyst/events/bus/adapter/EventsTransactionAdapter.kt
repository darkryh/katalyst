package io.github.darkryh.katalyst.events.bus.adapter

import io.github.darkryh.katalyst.events.DomainEvent
import io.github.darkryh.katalyst.events.bus.ApplicationEventBus
import io.github.darkryh.katalyst.events.bus.EventHandlingMode
import io.github.darkryh.katalyst.events.bus.eventWaveLimitError
import io.github.darkryh.katalyst.events.bus.deduplication.EventDeduplicationStore
import io.github.darkryh.katalyst.events.bus.deduplication.NoOpEventDeduplicationStore
import io.github.darkryh.katalyst.events.bus.validation.DefaultEventPublishingValidator
import io.github.darkryh.katalyst.events.bus.validation.EventPublishingValidator
import io.github.darkryh.katalyst.events.bus.validation.EventPublishingValidationException
import io.github.darkryh.katalyst.transactions.InternalTransactionApi
import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapter
import io.github.darkryh.katalyst.transactions.context.TransactionEventContext
import io.github.darkryh.katalyst.transactions.hooks.TransactionPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/**
 * Transaction adapter for event publishing concerns.
 *
 * Supports two event handling modes:
 *
 * **SYNC_BEFORE_COMMIT (Default):**
 * - Handlers execute BEFORE transaction commits
 * - By default, handler failures roll back the transaction
 * - No Saga pattern needed - automatic "under the hood" rollback
 * - Suitable for events that require transactional guarantees
 *
 * **ASYNC_AFTER_COMMIT:**
 * - Handlers execute AFTER transaction commits
 * - Handler failures don't rollback transaction (eventual consistency)
 * - Suitable for fire-and-forget notifications
 *
 * **Execution Priority**: 5 (medium priority - runs after persistence)
 *
 * **Phases Handled:**
 * - BEFORE_COMMIT: Drain waves of events, publishing synchronous events and deferring asynchronous events
 * - AFTER_COMMIT: Publish ASYNC_AFTER_COMMIT events (failures don't rollback)
 * - ON_ROLLBACK: Discard all pending events
 *
 * **Example:**
 * ```kotlin
 * // In service code within transaction:
 * transactionManager.transaction {
 *     val user = userRepository.save(newUser)
 *     eventBus.publish(UserCreatedEvent(user.id))  // SYNC_BEFORE_COMMIT - will rollback on failure
 * }
 * // If handler throws, entire transaction rolls back automatically
 * ```
 */
@OptIn(InternalTransactionApi::class)
class EventsTransactionAdapter(
    private val eventBus: ApplicationEventBus,
    private val validator: EventPublishingValidator = DefaultEventPublishingValidator({ eventBus.hasHandlers(it) }),
    private val deduplicationStore: EventDeduplicationStore = NoOpEventDeduplicationStore()
) : TransactionAdapter {
    private val logger = LoggerFactory.getLogger(EventsTransactionAdapter::class.java)
    private val validationOwner = Any()

    override fun name(): String = "Events"

    override fun priority(): Int = 5  // Medium priority - after persistence

    /**
     * Mark this adapter as critical:
     * If event publishing validation fails, the transaction must rollback
     * to prevent inconsistent state (DB changes without corresponding events)
     */
    override fun isCritical(): Boolean = true

    override suspend fun onPhase(phase: TransactionPhase, context: TransactionEventContext) {
        when (phase) {
            TransactionPhase.BEFORE_COMMIT_VALIDATION -> validateAllEvents(context)
            TransactionPhase.BEFORE_COMMIT -> publishSyncBeforeCommitEvents(context)
            TransactionPhase.AFTER_COMMIT -> publishAsyncAfterCommitEvents(context)
            TransactionPhase.ON_ROLLBACK -> discardPendingEvents(context)
            else -> Unit
        }
    }

    /**
     * Validate all pending events before committing the transaction.
     *
     * This is a critical validation: if any event cannot be published,
     * the entire transaction is rolled back.
     *
     * @param context The transaction context containing pending events
     * @throws EventPublishingValidationException if any event fails validation
     */
    private suspend fun validateAllEvents(context: TransactionEventContext) {
        val pendingEvents = context.pendingEventEntries()
        if (pendingEvents.isEmpty()) {
            logger.trace("No pending events to validate")
            return
        }

        logger.debug("Validating {} pending event(s) before transaction commit", pendingEvents.size)

        pendingEvents.forEach { validate(it.event) }
        context.defer(validationOwner, ValidatedEvents(pendingEvents.toSet()))
    }

    private suspend fun validate(event: DomainEvent) {
        val result = validator.validate(event)
        if (!result.isValid) {
            throw EventPublishingValidationException(event, result.error ?: "Validation failed")
        }
    }

    /**
     * Delivers synchronous events in FIFO waves and stages asynchronous events for after commit.
     * A final drain picks up publications from adapters that run later in BEFORE_COMMIT.
     */
    private suspend fun publishSyncBeforeCommitEvents(context: TransactionEventContext) {
        val validated = (context.drainDeferred(validationOwner).singleOrNull() as? ValidatedEvents)?.entries.orEmpty()
        val staged = mutableSetOf<String>()
        var waves = 0

        suspend fun drain() {
            while (true) {
                val wave = context.drainPendingEvents()
                if (wave.isEmpty()) return
                val events = wave.map { it.event }
                eventWaveLimitError(++waves, events)?.let { error(it) }

                wave.forEach { if (it !in validated) validate(it.event) }
                val (syncEvents, asyncEvents) = events.partition {
                    eventBus.getHandlerConfig(it).handlingMode == EventHandlingMode.SYNC_BEFORE_COMMIT
                }
                asyncEvents.forEach { context.defer(this, it) }

                for (event in syncEvents) {
                    val id = event.eventId
                    if (id in staged || deduplicationStore.isEventPublished(id)) {
                        logger.warn("Duplicate event detected and skipped: {} (eventId: {})", event::class.simpleName, id)
                        continue
                    }
                    staged.add(id)
                    if (eventBus.publishBeforeCommit(event, context)) {
                        context.defer(this, StagedEventId(id))
                    }
                }
            }
        }

        drain()
        context.drainAgainBeforeCommit(name()) { drain() }
    }

    /**
     * Publishes ASYNC_AFTER_COMMIT events after transaction commits.
     *
     * These events are published after the originating transaction context has exited.
     * Handler failures don't affect the transaction - they're logged and isolated.
     * This provides eventual consistency with decoupled systems.
     */
    private suspend fun publishAsyncAfterCommitEvents(context: TransactionEventContext) {
        val deferred = context.drainDeferred(this)
        for ((id) in deferred.filterIsInstance<StagedEventId>()) {
            try {
                deduplicationStore.markAsPublished(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Event {} was delivered but could not be marked as published: {}", id, e.message, e)
            }
        }
        val asyncEventsForAfterCommit = deferred.filterIsInstance<DomainEvent>()
        if (asyncEventsForAfterCommit.isEmpty()) {
            logger.trace("No async events to publish after transaction commit")
            return
        }

        logger.debug("Publishing {} async event(s) after transaction commit", asyncEventsForAfterCommit.size)
        var publishedCount = 0
        var failedCount = 0

        for (event in asyncEventsForAfterCommit) {
            val claimed = try {
                deduplicationStore.tryClaim(event.eventId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failedCount++
                io.github.darkryh.katalyst.events.bus.telemetry.EventsTelemetry.recordAsyncFailure()
                logger.error(
                    "Async event {} (eventId: {}) was not delivered because the deduplication store failed: {}",
                    event::class.simpleName,
                    event.eventId,
                    e.message,
                    e,
                )
                continue
            }
            if (!claimed) {
                logger.warn(
                    "Duplicate async event detected and skipped: {} (eventId: {})",
                    event::class.simpleName,
                    event.eventId
                )
                continue
            }

            logger.debug(
                "Publishing ASYNC event after commit: {} (eventId: {})",
                event::class.simpleName,
                event.eventId
            )

            try {
                eventBus.publish(event)
                deduplicationStore.markAsPublished(event.eventId)
                publishedCount++

                logger.debug("ASYNC event published successfully: {}", event::class.simpleName)
            } catch (e: Throwable) {
                withContext(NonCancellable) {
                    try {
                        deduplicationStore.releaseClaim(event.eventId)
                    } catch (releaseFailure: Exception) {
                        if (releaseFailure !== e) e.addSuppressed(releaseFailure)
                    }
                }
                if (e is CancellationException || e !is Exception) throw e
                failedCount++
                io.github.darkryh.katalyst.events.bus.telemetry.EventsTelemetry.recordAsyncFailure()
                logger.error(
                    "Failed to publish async event {} (eventId: {}): {} - Handler failures are isolated and don't rollback",
                    event::class.simpleName,
                    event.eventId,
                    e.message,
                    e
                )
                // Don't rethrow - async events are fire-and-forget
                // Failures are logged for monitoring/alerting
            }
        }

        logger.debug(
            "Finished publishing async events: {} published, {} failed (isolated from transaction)",
            publishedCount,
            failedCount
        )
    }

    /**
     * Discards all pending events when the transaction is rolled back.
     *
     * This prevents both SYNC and ASYNC events from being published if the transaction fails,
     * ensuring consistency between database state and domain events.
     *
     * SYNC events that failed are already rolled back via exception.
     * ASYNC events queued for after-commit are discarded here.
     *
     * @param context The transaction context containing pending events
     */
    private fun discardPendingEvents(context: TransactionEventContext) {
        context.clearDeferred(validationOwner)
        val pendingCount = context.getPendingEventCount()
        val asyncCount = context.getDeferredCount(this)

        if (pendingCount == 0 && asyncCount == 0) {
            logger.debug("No pending events to discard on rollback")
            return
        }

        logger.debug("Discarding {} pending event(s) due to transaction rollback", pendingCount)
        context.clearPendingEvents()

        if (asyncCount > 0) {
            logger.debug("Discarding {} async event(s) queued for after-commit due to rollback", asyncCount)
            context.clearDeferred(this)
        }

        logger.debug("Finished discarding pending events")
    }
}

@OptIn(InternalTransactionApi::class)
private class ValidatedEvents(val entries: Set<TransactionEventContext.PendingEvent>)

private data class StagedEventId(val id: String)
