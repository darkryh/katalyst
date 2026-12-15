package io.github.darkryh.katalyst.transactions.context

import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Internal transaction scope metadata bound to coroutine context.
 *
 * This context tracks the lifetime of a single root database transaction and
 * enables safe nested-join behavior without forcing explicit IDs in user code.
 */
internal class TransactionScopeContext(
    val transactionId: String,
    val workflowId: String?,
    depth: Int = 1,
    val serializationKey: String? = null,
    @Volatile var state: TransactionScopeState = TransactionScopeState.ACTIVE
) : AbstractCoroutineContextElement(Key) {
    @Volatile var transaction: org.jetbrains.exposed.v1.jdbc.JdbcTransaction? = null
    private val depthCounter = AtomicInteger(depth)
    val depth: Int get() = depthCounter.get()
    fun incrementDepth(): Int = depthCounter.incrementAndGet()
    fun decrementDepth(): Int = depthCounter.decrementAndGet()

    companion object Key : CoroutineContext.Key<TransactionScopeContext>
}

internal enum class TransactionScopeState {
    WAITING_FOR_PERMIT,
    ACTIVE,
    COMPLETED,
    ROLLED_BACK,
    CLOSED
}
