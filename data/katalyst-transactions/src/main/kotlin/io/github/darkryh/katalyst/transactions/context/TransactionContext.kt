package io.github.darkryh.katalyst.transactions.context

import io.github.darkryh.katalyst.transactions.InternalTransactionApi
import io.github.darkryh.katalyst.events.DomainEvent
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
 * and published after the transaction commits. State belongs to this context
 * instance, so it remains stable when a coroutine resumes on another thread.
 *
 * **Usage:**
 * ```kotlin
 * val transactionContext = TransactionEventContext()
 * withContext(transactionContext) {
 *     // Events published here are queued
 *     eventBus.publish(UserCreatedEvent(...))
 *
 *     // After transaction commits, events are auto-published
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
class TransactionEventContext : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TransactionEventContext>

    private val pendingEvents = ConcurrentLinkedQueue<DomainEvent>()
    private val deferredItems = ConcurrentHashMap<Any, ConcurrentLinkedQueue<Any>>()

    /**
     * Queues an event to be published after the transaction commits.
     *
     * @param event The domain event to queue
     */
    fun queueEvent(event: DomainEvent) {
        pendingEvents.add(event)
    }

    /**
     * Retrieves all pending events without removing them from the queue.
     *
     * @return List of queued events
     */
    fun getPendingEvents(): List<DomainEvent> {
        return pendingEvents.toList()
    }

    /**
     * Clears all pending events from the queue.
     * Called after events are published or transaction rolls back.
     */
    fun clearPendingEvents() {
        pendingEvents.clear()
    }

    /**
     * Checks if there are any pending events.
     *
     * @return true if events are queued, false otherwise
     */
    fun hasPendingEvents(): Boolean {
        return pendingEvents.isNotEmpty()
    }

    /**
     * Gets the count of pending events.
     *
     * @return Number of queued events
     */
    fun getPendingEventCount(): Int {
        return pendingEvents.size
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
        val pending = getPendingEvents()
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
                    clear()
                    pendingEvents.addAll(pending)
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
        pendingEvents.clear()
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
