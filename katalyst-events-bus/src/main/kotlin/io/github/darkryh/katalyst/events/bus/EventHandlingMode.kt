package io.github.darkryh.katalyst.events.bus

/**
 * Controls when event handlers are executed.
 *
 * - SYNC_BEFORE_COMMIT: Handlers run before commit. By default, failures roll back the transaction.
 * - ASYNC_AFTER_COMMIT: Handlers run after transaction commits (failures don't rollback)
 *
 * Default: SYNC_BEFORE_COMMIT for consistency, can override per event type
 */
enum class EventHandlingMode {
    /**
     * Synchronous mode: Event handlers execute BEFORE transaction commits.
     *
     * **Guarantees:**
     * - By default, a handler failure rolls back the transaction
     * - Strong consistency (all-or-nothing)
     * - Developer doesn't need saga pattern
     * - Simple API: handlers just throw on error
     *
     * **Trade-offs:**
     * - Slower (handlers block commit)
     * - Long-running handlers slow down transaction
     *
     * **Example:**
     * ```kotlin
     * transactionManager.transaction {
     *     account = repository.save(account)
     *     eventBus.publish(UserRegisteredEvent(account.id)) // Handler runs NOW
     *     // If handler fails here, entire tx rolls back
     * }
     * ```
     */
    SYNC_BEFORE_COMMIT,

    /**
     * Asynchronous mode: Event handlers execute AFTER transaction commits.
     *
     * **Guarantees:**
     * - Fast commit (handlers don't block)
     * - Eventual consistency
     * - Decoupled systems
     *
     * **Trade-offs:**
     * - If handler fails, can't rollback transaction
     * - May have partial state in database
     * - Requires idempotent handlers
     *
     * **Example:**
     * ```kotlin
     * transactionManager.transaction {
     *     account = repository.save(account)
     *     eventBus.publish(UserRegisteredEvent(account.id)) // Handler queued, runs LATER
     *     // Tx commits regardless of handler result
     * }
     * ```
     */
    ASYNC_AFTER_COMMIT
}

/**
 * Event handler configuration.
 *
 * Controls how specific event types are handled.
 */
data class EventHandlerConfig(
    /**
     * The event type this config applies to.
     */
    val eventType: String,

    /**
     * When to execute handlers for this event type.
     */
    val handlingMode: EventHandlingMode = EventHandlingMode.SYNC_BEFORE_COMMIT,

    /**
     * Time limit in milliseconds for each handler in [EventHandlingMode.SYNC_BEFORE_COMMIT].
     * Zero means no limit. Cancellation is cooperative. Blocking code runs to completion,
     * and a late return counts as a [java.util.concurrent.TimeoutException].
     */
    val timeoutMs: Long = 0,

    /**
     * Whether a before-commit handler failure rolls back the transaction. When false, the
     * failure is logged, the handler's database work and queued events are rolled back, and
     * other handlers continue. Outside a transaction, failures still throw
     * [io.github.darkryh.katalyst.events.bus.exception.EventPublishingException].
     */
    val failOnHandlerError: Boolean = true
) {
    init {
        require(timeoutMs >= 0) { "timeoutMs must be non-negative" }
    }
}
