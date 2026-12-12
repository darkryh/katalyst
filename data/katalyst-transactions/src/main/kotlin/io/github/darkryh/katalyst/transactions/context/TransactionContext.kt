package io.github.darkryh.katalyst.transactions.context

import io.github.darkryh.katalyst.transactions.InternalTransactionApi
import io.github.darkryh.katalyst.events.DomainEvent
import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapterException
import io.github.darkryh.katalyst.transactions.hooks.TransactionPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Manages pending domain events within a transaction context.
 *
 * This context element allows events to be queued during transaction execution
 * and published in the appropriate commit phase. State belongs to this context
 * instance, so it remains stable when a coroutine resumes on another thread.
 *
 * **Usage:**
 * ```kotlin
 * val transactionContext = TransactionEventContext()
 * withContext(transactionContext) {
 *     // Events published here are queued
 *     eventBus.publish(UserCreatedEvent(...))
 *
 *     // The transaction manager publishes these during commit processing
 *     val events = transactionContext.getPendingEvents()
 * }
 * ```
 *
 * **Key Features:**
 * - Thread-safe event queue management
 * - Automatic cleanup on context exit
 * - No manual event handling required
 * - Transparent to application code
 */
@OptIn(InternalTransactionApi::class)
class TransactionEventContext : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TransactionEventContext>

    private val pendingLock = Any()
    private var pendingEvents = ArrayDeque<PendingEvent>()
    private val deferredItems = ConcurrentHashMap<Any, ConcurrentLinkedQueue<Any>>()
    private val beforeCommitDrains = mutableListOf<Pair<String, suspend () -> Unit>>()

    /**
     * Queues an event for commit processing.
     *
     * @param event The domain event to queue
     */
    fun queueEvent(event: DomainEvent) {
        synchronized(pendingLock) { pendingEvents.addLast(PendingEvent(event)) }
    }

    /**
     * Retrieves all pending events without removing them from the queue.
     *
     * @return List of queued events
     */
    fun getPendingEvents(): List<DomainEvent> {
        return synchronized(pendingLock) { pendingEvents.map { it.event } }
    }

    /**
     * Clears all pending events from the queue.
     * Called when the transaction rolls back.
     */
    fun clearPendingEvents() {
        synchronized(pendingLock) { pendingEvents.clear() }
    }

    /**
     * Checks if there are any pending events.
     *
     * @return true if events are queued, false otherwise
     */
    fun hasPendingEvents(): Boolean {
        return synchronized(pendingLock) { pendingEvents.isNotEmpty() }
    }

    /**
     * Gets the count of pending events.
     *
     * @return Number of queued events
     */
    fun getPendingEventCount(): Int {
        return synchronized(pendingLock) { pendingEvents.size }
    }

    /** Identifies one enqueue operation, even when callers publish the same event instance twice. */
    @InternalTransactionApi
    class PendingEvent internal constructor(val event: DomainEvent)

    /** Takes a snapshot of the current queue entries for validation or removal. */
    @InternalTransactionApi
    fun pendingEventEntries(): List<PendingEvent> =
        synchronized(pendingLock) { pendingEvents.toList() }

    /** Detaches the current wave atomically, leaving later publications queued for the next wave. */
    @InternalTransactionApi
    fun drainPendingEvents(): List<PendingEvent> = synchronized(pendingLock) {
        if (pendingEvents.isEmpty()) emptyList() else pendingEvents.also { pendingEvents = ArrayDeque() }
    }

    internal fun removePendingEvents(entries: List<PendingEvent>) {
        val removed = entries.toHashSet()
        synchronized(pendingLock) { pendingEvents.removeAll(removed) }
    }

    /** Registers an adapter's final drain after all before-commit adapters have run. */
    @InternalTransactionApi
    fun drainAgainBeforeCommit(adapterName: String, drain: suspend () -> Unit) {
        beforeCommitDrains.add(adapterName to drain)
    }

    /** Runs the final drains. Failures are reported like any other critical before-commit failure. */
    internal suspend fun finishBeforeCommit() {
        val drains = beforeCommitDrains.toList()
        beforeCommitDrains.clear()
        for ((adapterName, drain) in drains) {
            try {
                drain()
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (failure is TransactionSavepointException) throw failure
                throw TransactionAdapterException(
                    "Critical adapter(s) failed during ${TransactionPhase.BEFORE_COMMIT}: $adapterName",
                    failure,
                )
            }
        }
    }

    internal fun discardBeforeCommitDrains() {
        beforeCommitDrains.clear()
    }

    /** Stores work owned by an adapter until a later transaction phase. */
    fun defer(owner: Any, item: Any) {
        deferredItems.computeIfAbsent(owner) { ConcurrentLinkedQueue() }.add(item)
    }

    /** Removes and returns all deferred work for [owner]. */
    fun drainDeferred(owner: Any): List<Any> =
        deferredItems.remove(owner)?.toList().orEmpty()

    /** Discards deferred work for [owner], returning the number of removed items. */
    fun clearDeferred(owner: Any): Int = deferredItems.remove(owner)?.size ?: 0

    /** Returns the deferred item count for diagnostics and lifecycle tests. */
    fun getDeferredCount(owner: Any): Int = deferredItems[owner]?.size ?: 0

    internal fun deferredCount(): Int = deferredItems.values.sumOf { it.size }

    /**
     * Isolates work on the active JDBC transaction. Failed results roll back database changes and
     * restore the event queues. Savepoint failures escape so the enclosing transaction can abort.
     */
    @InternalTransactionApi
    suspend fun <T> withSavepoint(
        shouldRollback: (T) -> Boolean = { false },
        block: suspend () -> Result<T>,
    ): Result<T> {
        val coroutineContext = currentCoroutineContext()
        val scope = coroutineContext[TransactionScopeContext]
        val transaction = scope?.transaction
        if (transaction == null || scope.state != TransactionScopeState.ACTIVE) return block()

        // Use Exposed's DAO lifecycle only when Exposed loaded it. A nested transaction flushes
        // DAO work on success and invalidates pending writes and cached entities on rollback.
        val dao = JdbcTransaction.globalInterceptors.firstOrNull {
            it.javaClass.name == "org.jetbrains.exposed.v1.dao.EntityLifecycleInterceptor"
        }
        val connection = transaction.connection
        val savepoint = try {
            dao?.beforeCommit(transaction) // Preserve pending DAO writes from earlier work.
            connection.setSavepoint("katalyst_${UUID.randomUUID().toString().replace("-", "")}")
        } catch (failure: Exception) {
            coroutineContext.ensureActive()
            throw TransactionSavepointException("Could not create handler savepoint", failure)
        }
        val pending = pendingEventEntries()
        val deferred = deferredItems.mapValues { (_, items) -> items.toList() }
        var succeeded = false
        var handlerFailure: Throwable? = null
        try {
            val result = block()
            coroutineContext.ensureActive()
            handlerFailure = result.exceptionOrNull()
            if (result.isSuccess && !shouldRollback(result.getOrThrow())) {
                try {
                    dao?.beforeCommit(transaction) // Force deferred SQL inside the savepoint.
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    handlerFailure = failure
                    return Result.failure(failure)
                }
                coroutineContext.ensureActive()
                succeeded = true
            }
            return result
        } catch (failure: Throwable) {
            handlerFailure = failure
            throw failure
        } finally {
            try {
                if (!succeeded) {
                    connection.rollback(savepoint)
                    dao?.beforeRollback(transaction)
                    synchronized(pendingLock) { pendingEvents = ArrayDeque(pending) }
                    deferredItems.clear()
                    deferred.forEach { (owner, items) -> items.forEach { defer(owner, it) } }
                }
                connection.releaseSavepoint(savepoint)
            } catch (failure: Exception) {
                coroutineContext.ensureActive()
                throw TransactionSavepointException("Could not clean up handler savepoint", failure).apply {
                    handlerFailure?.let(::addSuppressed)
                }
            }
        }
    }

    /** Clears every payload retained by this transaction context. */
    fun clear() {
        clearPendingEvents()
        deferredItems.clear()
    }

    override fun toString(): String = "TransactionEventContext(pending=${getPendingEventCount()})"
}

internal class TransactionSavepointException(message: String, cause: Exception) : IllegalStateException(message, cause)

/**
 * Gets the transaction event context from the current coroutine context.
 *
 * @return The TransactionEventContext if present, null otherwise
 */
fun CoroutineContext.getTransactionEventContext(): TransactionEventContext? {
    return this[TransactionEventContext]
}

/**
 * Checks if we're currently in a transaction context.
 *
 * @return true if a TransactionEventContext is active, false otherwise
 */
fun CoroutineContext.isInTransactionContext(): Boolean {
    return this[TransactionEventContext] != null
}
