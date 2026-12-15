package io.github.darkryh.katalyst.transactions.manager

import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapter
import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapterRegistry
import io.github.darkryh.katalyst.transactions.config.RetryPolicy
import io.github.darkryh.katalyst.transactions.config.TransactionExceptionSeverity
import io.github.darkryh.katalyst.transactions.config.TransactionIsolationLevel
import io.github.darkryh.katalyst.transactions.config.TransactionConfig
import io.github.darkryh.katalyst.transactions.context.TransactionEventContext
import io.github.darkryh.katalyst.transactions.context.TransactionScopeContext
import io.github.darkryh.katalyst.transactions.context.TransactionScopeState
import io.github.darkryh.katalyst.transactions.exception.TransactionTimeoutException
import io.github.darkryh.katalyst.transactions.telemetry.TransactionTelemetry
import io.github.darkryh.katalyst.transactions.hooks.TransactionPhase
import io.github.darkryh.katalyst.transactions.workflow.CurrentWorkflowContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.inTopLevelSuspendTransaction
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.milliseconds
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager as ExposedTransactionManager

/**
 * Database transaction manager for handling suspended transactions with adapter support.
 *
 * This manager wraps Exposed's `inTopLevelSuspendTransaction` to provide:
 * - Clean suspend function API
 * - Automatic transaction management (commit/rollback)
 * - Adapter system for decoupled cross-cutting concerns
 * - Event context for queueing events until after commit
 * - IO dispatcher by default for non-blocking operations
 * - Proper error handling and cleanup
 *
 * **Architecture:**
 * Services use this manager to execute repository operations within a transaction.
 * Repositories do NOT have suspended functions - they execute synchronously within
 * the transaction context provided by this manager.
 *
 * Modules register `TransactionAdapter` instances to handle their concerns:
 * - Persistence module registers adapter for DB state
 * - Events module registers adapter for event publishing
 * - Future modules register adapters for their concerns
 *
 * ```
 * Service Layer (suspend):
 *   └─ transactionManager.transaction {
 *       ├─ Repository.findById(id)        // sync, uses connection from context
 *       ├─ validate(entity)               // sync
 *       ├─ Repository.save(entity)        // sync, uses connection from context
 *       └─ eventDispatcher.dispatch(...)  // sync or suspend
 *   }
 * ```
 *
 * **Transaction Lifecycle with Adapters:**
 * ```
 * 1. transaction { block }
 * 2. Create TransactionEventContext
 * 3. Execute BEFORE_BEGIN adapters
 * 4. Begin Exposed transaction
 * 5. Execute AFTER_BEGIN adapters
 * 6. Execute user block
 * 7. Execute BEFORE_COMMIT_VALIDATION adapters (NEW - P0 critical validation)
 * 8. Execute BEFORE_COMMIT adapters (still in TX)
 * 9. Commit database transaction
 * 10. AFTER_COMMIT hooks (outside TX)
 * 11. Return result
 *
 * Or on error:
 * 1-6. (same as above)
 * 7. Exception thrown in block or validation fails
 * 8. ON_ROLLBACK hooks
 * 9. Rollback database transaction
 * 10. AFTER_ROLLBACK hooks
 * 11. Re-throw exception
 * ```
 *
 * **Example Usage:**
 * ```kotlin
 * class UserService(
 *     private val userRepository: UserRepository,
 *     private val transactionManager: DatabaseTransactionManager,
 *     private val eventBus: EventBus
 * ) {
 *     override lateinit var transactionManager: DatabaseTransactionManager
 *
 *     suspend fun createUser(dto: CreateUserDTO): User {
 *         // Validate input (sync)
 *         userValidator.validate(dto)
 *
 *         // Run repository operations in transaction
 *         return transactionManager.transaction {
 *             // All these run within the same database transaction
 *             val existing = userRepository.findByEmail(dto.email)
 *             if (existing != null) {
 *                 throw ValidationException("Email already exists")
 *             }
 *
 *             val user = userRepository.save(User.from(dto))
 *
 *             // This event is queued, not published yet
 *             eventBus.publish(UserCreatedEvent(user.id))
 *
 *             user
 *             // Transaction commits here if no exception
 *         }
 *         // After transaction commits: queued events are published
 *     }
 * }
 * ```
 *
 * **Error Handling:**
 * If any exception is thrown within the transaction block, the transaction
 * will be automatically rolled back. The exception will be propagated to the caller.
 *
 * @property database The Exposed Database instance
 * @property adapterRegistry The registry managing transaction adapters
 */
class DatabaseTransactionManager(
    private val database: Database,
    private val adapterRegistry: TransactionAdapterRegistry = TransactionAdapterRegistry(),
    private val defaultTransactionConfig: TransactionConfig = TransactionConfig()
) : TransactionManager {

    private val keys = TransactionKeys()
    private val warnedExposedRetries = AtomicBoolean(false)
    private val warnedIntegrityRetryVeto = AtomicBoolean(false)

    private var jdbcDispatcher: CoroutineDispatcher = Dispatchers.IO
    private var connectionPermits: Semaphore? = null

    /** Creates a manager sharing bounded JDBC execution with other users of the pool. */
    constructor(
        database: Database,
        jdbcExecutor: JdbcTransactionExecutor,
        adapterRegistry: TransactionAdapterRegistry = TransactionAdapterRegistry(),
        defaultTransactionConfig: TransactionConfig = TransactionConfig(),
    ) : this(database, adapterRegistry, defaultTransactionConfig, jdbcExecutor.dispatcher) {
        connectionPermits = jdbcExecutor.permits
    }

    /**
     * Creates a manager with a dispatcher for root JDBC transactions.
     *
     * @param jdbcDispatcher Dispatcher for root JDBC work. Its parallelism should exceed the
     * pool size plus concurrent waiters. Otherwise blocked checkouts can prevent suspended
     * connection holders from resuming. Use [JdbcTransactionExecutor] for bounded admission.
     */
    constructor(
        database: Database,
        adapterRegistry: TransactionAdapterRegistry = TransactionAdapterRegistry(),
        defaultTransactionConfig: TransactionConfig = TransactionConfig(),
        jdbcDispatcher: CoroutineDispatcher,
    ) : this(database, adapterRegistry, defaultTransactionConfig) {
        this.jdbcDispatcher = jdbcDispatcher
    }

    companion object {
        private val logger = LoggerFactory.getLogger(DatabaseTransactionManager::class.java)
    }

    /**
     * Executes a block of code within a database transaction with timeout and retry support.
     *
     * Joins an active Katalyst transaction for this manager's database. Calls inside another
     * database's transaction start an independent transaction with this manager's adapters.
     *
     * **Timeout & Retry Behavior:**
     * - Each attempt has a configurable timeout (default 30 seconds)
     * - Confirmed aborts use millisecond backoff. Connection checkout uses slower retries.
     * - Defaults retry confirmed transaction aborts and transient checkout failures
     * - Non-retryable exceptions (validation, auth, constraints) fail immediately
     *
     * **Execution Flow with Retries:**
     * 1. Start attempt #1
     * 2. If timeout: throw TransactionTimeoutException, may retry
     * 3. If transient error: wait backoff delay, retry
     * 4. If non-transient error: fail immediately
     * 5. If success: return result
     *
     * @param workflowId Optional workflow ID for operation tracking
     * @param config Transaction configuration with timeout, retry policy, isolation level
     * @param T The return type of the block
     * @param block The suspend function to execute within the transaction
     * @return The result of the block
     * @throws TransactionTimeoutException If transaction exceeds timeout (after all retries)
     * @throws Exception If block throws non-retryable exception
     */
    override suspend fun <T> transaction(
        workflowId: String?,
        config: TransactionConfig?,
        block: suspend Transaction.() -> T
    ): T {
        val activeConfig = config ?: defaultTransactionConfig
        val currentScope = currentCoroutineContext()[TransactionScopeContext]

        val existingTransaction = ExposedTransactionManager.currentOrNull()?.takeIf { it.db === database }
        if (existingTransaction != null && currentScope?.transaction === existingTransaction &&
            currentScope.state == TransactionScopeState.ACTIVE
        ) {
            require(activeConfig.serializationKey == null || activeConfig.serializationKey == currentScope.serializationKey) {
                "A nested transaction cannot acquire a new serialization key. Set the key on the root transaction."
            }
            warnIfIsolationCannotBeApplied(activeConfig, existingTransaction, workflowId, currentScope)
            val depth = currentScope.incrementDepth()
            logger.debug("Joining transaction scope {} at depth {}", currentScope.transactionId, depth)
            return try {
                block(existingTransaction)
            } finally {
                currentScope.decrementDepth()
            }
        } else if (existingTransaction != null && currentScope == null) {
            logger.warn(
                "Exposed current transaction exists without scope context; treating as non-joinable and starting new root transaction " +
                    "(workflowId={})",
                workflowId ?: CurrentWorkflowContext.get() ?: "unknown"
            )
        } else if (existingTransaction != null && currentScope?.state != TransactionScopeState.ACTIVE) {
            logger.warn(
                "Exposed current transaction exists but scope state is {}; treating as non-joinable and starting new root transaction " +
                    "(workflowId={}, txScopeId={})",
                currentScope?.state,
                workflowId ?: currentScope?.workflowId ?: CurrentWorkflowContext.get() ?: "unknown",
                currentScope?.transactionId ?: "unknown"
            )
        }

        val previousWorkflowId = CurrentWorkflowContext.get()
        val resolvedWorkflowId = workflowId ?: previousWorkflowId ?: UUID.randomUUID().toString()

        return withContext(CurrentWorkflowContext.asContextElement(resolvedWorkflowId)) {
            val start = kotlin.time.TimeSource.Monotonic.markNow()
            val policy = activeConfig.retryPolicy
            val maxAttempts = policy.maxRetries + 1
            fun elapsedMs() = start.elapsedNow().inWholeMilliseconds
            var window = policy.retryWindowMs
            fun expired(waitMs: Long = 0): Boolean = window?.let { waitMs >= it - elapsedMs() } ?: false
            var previousFailure: Exception? = null
            for (attempt in 0 until maxAttempts) {
                var waitMs = 0L
                val outcomeState = AttemptState<T>()
                var committedFailure: Exception? = null
                val eventContext = TransactionEventContext()
                val scopeContext = TransactionScopeContext(UUID.randomUUID().toString(), resolvedWorkflowId, serializationKey = activeConfig.serializationKey)
                val tracked = synchronized(activeAttempts) {
                    if (activeAttempts.size >= 128) false else {
                        activeAttempts[scopeContext.transactionId] = ActiveAttempt(scopeContext, eventContext, System.nanoTime())
                        true
                    }
                }
                try {
                    var result: ResultBox<T>? = null
                    try {
                        // Include dispatcher queueing, key and pool waits in the attempt budget.
                        // Arm the timer on the JDBC dispatcher to use real time even in runTest.
                        val enqueued = kotlin.time.TimeSource.Monotonic.markNow()
                        result = withContext(jdbcDispatcher) {
                            withTimeoutOrNull(activeConfig.timeout - enqueued.elapsedNow()) {
                                keys.run(activeConfig.serializationKey) {
                                    currentCoroutineContext().ensureActive()
                                    if (attempt > 0 && expired()) throw checkNotNull(previousFailure)
                                    ResultBox(executeTransactionBlock(
                                        resolvedWorkflowId, activeConfig, eventContext, scopeContext, outcomeState, block,
                                    ) {
                                        if (attempt > 0) {
                                            if (expired()) throw checkNotNull(previousFailure)
                                            TransactionTelemetry.recordRetry()
                                        }
                                    })
                                }
                            }
                        } ?: outcomeState.committedResult() ?: throw TransactionTimeoutException(
                            message = "Transaction timeout after ${activeConfig.timeout}",
                            transactionId = resolvedWorkflowId,
                            attemptNumber = attempt,
                            timeout = activeConfig.timeout,
                        )
                    } catch (e: Exception) {
                        val committedBox: ResultBox<T>? = outcomeState.committedResult()
                        if (committedBox != null) {
                            committedFailure = e
                            result = committedBox
                        } else {
                            // Do not change failure classification or restart the attempt counter
                            // when a new connection is needed after a database abort.
                            val schedule = policy.forFailure(outcomeState.acquisitionFailed)
                            window = policy.windowMillis(outcomeState.acquisitionFailed)
                            val retry = attempt < schedule.maxRetries && !expired() && (!outcomeState.commitBoundary || outcomeState.isCommitAbort(e)) &&
                                shouldRetryException(
                                    e, activeConfig.retryPolicy, attempt, maxAttempts, outcomeState.acquisitionFailed,
                                    onIntegrityRetryVeto = ::warnIntegrityRetryVeto,
                                )
                            if (retry) waitMs = schedule.delayMillis(attempt)
                            if (!retry || expired(waitMs)) {
                                if (e !is CancellationException) logNonRetryableException(resolvedWorkflowId, e, activeConfig)
                                val elapsed = elapsedMs()
                                when {
                                    e is TransactionTimeoutException -> TransactionTelemetry.recordTimeout(elapsed)
                                    !outcomeState.commitBoundary || outcomeState.isCommitAbort(e) -> TransactionTelemetry.recordRollback(elapsed)
                                }
                                throw e
                            }
                            previousFailure = e
                            logger.debug("Attempt {} failed for transaction {}, retrying in {} ms", attempt + 1, resolvedWorkflowId, waitMs)
                        }
                    }
                    val committed = result
                    if (committed != null) {
                        TransactionTelemetry.recordCommit(elapsedMs())
                        withContext(NonCancellable) {
                            adapterRegistry.executeAdapters(
                                TransactionPhase.AFTER_COMMIT,
                                eventContext,
                                phaseLoggingEnabled = activeConfig.phaseLoggingEnabled,
                            )
                        }
                        committedFailure?.let { throw it }
                        return@withContext committed.value
                    }
                } finally {
                    if (tracked) synchronized(activeAttempts) { activeAttempts.remove(scopeContext.transactionId) }
                    eventContext.discardBeforeCommitDrains()
                    eventContext.clear()
                    scopeContext.state = TransactionScopeState.CLOSED
                }
                delay(waitMs.milliseconds)
            }
            error("No transaction attempt was executed")
        }
    }

    private fun warnIntegrityRetryVeto() {
        if (warnedIntegrityRetryVeto.compareAndSet(false, true)) {
            logger.warn(
                "A SQLState 23xxx integrity violation matched RetryPolicy.retryableExceptions and was vetoed. " +
                    "Use RetryPolicy.retryIf to opt in to retrying specific integrity violations."
            )
        }
    }

    /** Maps an explicit isolation level to JDBC, or inherits the connection's level. */
    private fun TransactionConfig.jdbcIsolationOverride(): Int? = when (isolationLevel) {
        null -> null
        TransactionIsolationLevel.READ_COMMITTED -> Connection.TRANSACTION_READ_COMMITTED
        TransactionIsolationLevel.READ_UNCOMMITTED -> Connection.TRANSACTION_READ_UNCOMMITTED
        TransactionIsolationLevel.REPEATABLE_READ -> Connection.TRANSACTION_REPEATABLE_READ
        TransactionIsolationLevel.SERIALIZABLE -> Connection.TRANSACTION_SERIALIZABLE
    }

    /**
     * A joined transaction reuses the connection (and therefore the isolation level) of the
     * transaction it joins. Warn when an explicit request differs from that level.
     */
    private fun warnIfIsolationCannotBeApplied(
        config: TransactionConfig,
        existingTransaction: JdbcTransaction,
        workflowId: String?,
        currentScope: TransactionScopeContext
    ) {
        val requested = config.jdbcIsolationOverride() ?: return
        if (requested == existingTransaction.transactionIsolation) return

        logger.warn(
            "Requested isolation level {} cannot be applied while joining an already-open transaction " +
                "(workflowId={}, txScopeId={}); the joined transaction keeps JDBC isolation level {}. " +
                "Start a separate root transaction if the level really must differ.",
            config.isolationLevel,
            workflowId ?: currentScope.workflowId ?: CurrentWorkflowContext.get() ?: "unknown",
            currentScope.transactionId,
            existingTransaction.transactionIsolation
        )
    }

    // Acquire after BEFORE_BEGIN and release before rollback and after-commit
    // callbacks. Those callbacks can start independent transactions on this pool.
    private suspend fun <T> withConnectionPermit(
        events: TransactionEventContext,
        scope: TransactionScopeContext,
        block: suspend CoroutineScope.() -> T,
    ): T {
        val permits = connectionPermits
        if (permits != null && !permits.tryAcquire()) {
            scope.state = TransactionScopeState.WAITING_FOR_PERMIT
            permits.acquire()
            scope.state = TransactionScopeState.ACTIVE
        }
        try {
            return withContext(events + scope, block)
        } finally {
            permits?.release()
        }
    }

    /**
     * Executes the actual transaction block with event context.
     */
    private suspend fun <T> executeTransactionBlock(
        txId: String,
        config: TransactionConfig,
        transactionEventContext: TransactionEventContext,
        transactionScopeContext: TransactionScopeContext,
        outcomeState: AttemptState<T>,
        block: suspend Transaction.() -> T,
        onAdmitted: () -> Unit,
    ): T {
        return try {
            // Phase 1: BEFORE_BEGIN adapters
            if (config.phaseLoggingEnabled) {
                logger.debug("Executing BEFORE_BEGIN adapters for workflow: {}", txId)
            }
            adapterRegistry.executeAdapters(
                TransactionPhase.BEFORE_BEGIN,
                transactionEventContext,
                phaseLoggingEnabled = config.phaseLoggingEnabled
            )

            withConnectionPermit(transactionEventContext, transactionScopeContext) {
                currentCoroutineContext().ensureActive()
                onAdmitted()
                if (database.config.defaultMaxAttempts > 1 && warnedExposedRetries.compareAndSet(false, true)) {
                    logger.warn(
                        "Exposed defaultMaxAttempts is greater than one; managed statements use one attempt. " +
                            "Set defaultMaxAttempts to 1 to also disable retries during Exposed schema setup."
                    )
                }
                inTopLevelSuspendTransaction(db = database, transactionIsolation = config.jdbcIsolationOverride()) {
                    maxAttempts = 1
                    try {
                        // Exposed checks out the JDBC connection lazily.
                        connection.connection
                    } catch (e: Exception) {
                        outcomeState.acquisitionFailed = true
                        throw e
                    }
                    transactionScopeContext.transaction = this
                    registerInterceptor(object : StatementInterceptor {
                        private val committedKey = Key<Boolean>()

                        // Exposed restores this data after JDBC commit and before calling global interceptors.
                        override fun keepUserDataInTransactionStoreOnCommit(
                            userData: Map<Key<*>, Any?>,
                        ): Map<Key<*>, Any?> = mapOf(committedKey to true)

                        override fun afterCommit(transaction: Transaction) {
                            outcomeState.committed = true
                        }

                        override fun beforeRollback(transaction: Transaction) {
                            if (transaction.getUserData(committedKey) == true) {
                                outcomeState.committed = true
                            } else {
                                outcomeState.rollbackBeforeCommitConfirmation = true
                            }
                        }
                    })
                    adapterRegistry.executeAdapters(
                        TransactionPhase.AFTER_BEGIN,
                        transactionEventContext,
                        phaseLoggingEnabled = config.phaseLoggingEnabled,
                    )
                    if (config.phaseLoggingEnabled) {
                        logger.debug(
                            "Transaction context established, executing block (workflowId={}, txScopeId={})",
                            txId,
                            transactionScopeContext.transactionId
                        )
                    }
                    val outcome = block()

                    // Phase 3: BEFORE_COMMIT_VALIDATION adapters (P0 Critical)
                    // NEW: Validate critical aspects (e.g., all pending events have handlers)
                    // This phase MUST succeed or transaction rolls back
                    if (config.phaseLoggingEnabled) {
                        logger.debug("Executing BEFORE_COMMIT_VALIDATION adapters inside transaction")
                    }
                    adapterRegistry.executeAdapters(
                        TransactionPhase.BEFORE_COMMIT_VALIDATION,
                        transactionEventContext,
                        failFast = true,
                        phaseLoggingEnabled = config.phaseLoggingEnabled
                    )

                    // Phase 4: BEFORE_COMMIT adapters (still in TX)
                    if (config.phaseLoggingEnabled) {
                        logger.debug("Executing BEFORE_COMMIT adapters inside transaction")
                    }
                    adapterRegistry.executeAdapters(
                        TransactionPhase.BEFORE_COMMIT,
                        transactionEventContext,
                        failFast = true,
                        phaseLoggingEnabled = config.phaseLoggingEnabled
                    )
                    transactionEventContext.finishBeforeCommit()

                    // Blocking JDBC and user code can return after the deadline without suspending.
                    currentCoroutineContext().ensureActive()
                    outcomeState.result = ResultBox(outcome)
                    outcomeState.commitBoundary = true
                    outcome
                }
            }

        } catch (e: Exception) {
            // Avoid duplicate ERROR logs. Final severity is logged by retry/finalization flow.
            logger.debug(
                "Transaction attempt failed for workflow: {} - {}: {}",
                txId,
                e::class.simpleName,
                e.message,
                e
            )
            if (outcomeState.committed || (outcomeState.commitBoundary && !outcomeState.isCommitAbort(e))) throw e
            transactionScopeContext.state = TransactionScopeState.ROLLED_BACK

            // Phase 5: ON_ROLLBACK adapters
            if (config.phaseLoggingEnabled) {
                logger.debug("Executing ON_ROLLBACK adapters")
            }
            try {
                withContext(NonCancellable + transactionEventContext) {
                    adapterRegistry.executeAdapters(
                        TransactionPhase.ON_ROLLBACK,
                        transactionEventContext,
                        phaseLoggingEnabled = config.phaseLoggingEnabled
                    )
                }
            } catch (adapterError: Exception) {
                logger.warn("Error in ON_ROLLBACK adapter, continuing rollback", adapterError)
            }

            // Phase 6: AFTER_ROLLBACK adapters
            if (config.phaseLoggingEnabled) {
                logger.debug("Executing AFTER_ROLLBACK adapters")
            }
            try {
                withContext(NonCancellable + transactionEventContext) {
                    adapterRegistry.executeAdapters(
                        TransactionPhase.AFTER_ROLLBACK,
                        transactionEventContext,
                        phaseLoggingEnabled = config.phaseLoggingEnabled
                    )
                }
            } catch (adapterError: Exception) {
                logger.warn("Error in AFTER_ROLLBACK adapter, continuing", adapterError)
            }

            throw e
        }
    }

    private fun logNonRetryableException(
        transactionId: String,
        exception: Exception,
        config: TransactionConfig
) {
        when (config.exceptionSeverityClassifier.classify(exception, config)) {
            TransactionExceptionSeverity.INFO -> {
                logger.info(
                    "Non-retryable exception in transaction {} - {}: {}",
                    transactionId,
                    exception::class.simpleName,
                    exception.message
                )
            }

            TransactionExceptionSeverity.WARN -> {
                logger.debug(
                    "Expected non-retryable exception in transaction {} - {}: {}",
                    transactionId,
                    exception::class.simpleName,
                    exception.message
                )
            }

            TransactionExceptionSeverity.ERROR -> {
                logger.error(
                    "Non-retryable exception in transaction {} - {}: {}",
                    transactionId,
                    exception::class.simpleName,
                    exception.message
                )
                logger.debug(
                    "Non-retryable exception stack trace for transaction {}",
                    transactionId,
                    exception
                )
            }
        }
    }

    /**
     * Registers a transaction adapter.
     *
     * Adapters are executed in priority order during transaction phases.
     * Multiple adapters can be registered; they execute independently.
     *
     * @param adapter The adapter to register
     */
    override fun addAdapter(adapter: TransactionAdapter) {
        adapterRegistry.register(adapter)
    }

    /**
     * Unregisters a transaction adapter.
     *
     * Mainly used for testing/cleanup. In production, adapters typically persist
     * for the application lifetime after registration during DI bootstrap.
     *
     * @param adapter The adapter to remove
     */
    override fun removeAdapter(adapter: TransactionAdapter) {
        adapterRegistry.unregister(adapter)
    }

    /** Number of registered transaction adapters for diagnostics. */
    fun getAdapterCount(): Int = adapterRegistry.size()

    private data class ActiveAttempt(
        val scope: TransactionScopeContext,
        val events: TransactionEventContext,
        val startedNanos: Long,
    )

    private val activeAttempts = linkedMapOf<String, ActiveAttempt>()

    /** A bounded diagnostic view of a root transaction attempt and its joined depth. */
    data class ActiveTransaction(
        val transactionId: String,
        val workflowId: String?,
        val state: String,
        val depth: Int,
        val ageMs: Long,
        val pendingEvents: Int,
        val deferredSideEffects: Int,
    )

    /** Returns open transaction attempts without resolving a connection or consuming queued work. */
    fun activeTransactions(): List<ActiveTransaction> {
        val attempts = synchronized(activeAttempts) { activeAttempts.values.toList() }
        val now = System.nanoTime()
        return attempts.map { (scope, events, started) ->
            ActiveTransaction(
                scope.transactionId, scope.workflowId, scope.state.name, scope.depth,
                (now - started) / 1_000_000, events.getPendingEventCount(), events.deferredCount(),
            )
        }
    }

    /** Adapter identity and ordering metadata for this transaction manager. */
    data class AdapterInfo(val name: String, val priority: Int, val critical: Boolean)

    /** Returns the registered adapters' metadata in execution order. */
    fun adapterInventory(): List<AdapterInfo> =
        adapterRegistry.getAdapters().map { AdapterInfo(it.name(), it.priority(), it.isCritical()) }

    /** Returns the configuration used when the caller supplies no transaction overrides. */
    fun defaultConfiguration(): TransactionConfig = defaultTransactionConfig
}

internal fun shouldRetryException(
    exception: Exception,
    retryPolicy: RetryPolicy,
    attempt: Int,
    maxAttempts: Int,
    acquisitionFailed: Boolean = false,
    onIntegrityRetryVeto: (() -> Unit)? = null,
): Boolean {
    if (attempt >= maxAttempts - 1) return false
    if (exception.causeChain().any { it is CancellationException }) return false
    if (retryPolicy.retryIf?.invoke(exception) == true) return true
    if (exception.causeChain().filterIsInstance<SQLException>().any { it.sqlState?.startsWith("23") == true }) {
        if (onIntegrityRetryVeto != null && exception.matchesAny(retryPolicy.retryableExceptions)) {
            onIntegrityRetryVeto()
        }
        return false
    }
    if (exception.matchesAny(retryPolicy.nonRetryableExceptions)) return false
    if (exception.matchesAny(retryPolicy.retryableExceptions)) return true
    return exception.isConfirmedAbort() || (acquisitionFailed &&
        exception.causeChain().filterIsInstance<SQLException>().any {
            it is SQLTransientConnectionException || it.sqlState == "08001" || it.sqlState == "08004"
        })
}

internal fun Throwable.causeChain(): Sequence<Throwable> = sequence {
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var cause: Throwable? = this@causeChain
    while (cause != null && visited.add(cause)) {
        yield(cause)
        cause = cause.cause
    }
}

internal fun Throwable.matchesAny(types: Set<KClass<out Exception>>): Boolean =
    causeChain().any { cause -> cause is Exception && types.any { it.isInstance(cause) } }

private class ResultBox<T>(val value: T)

private class AttemptState<T> {
    @Volatile var result: ResultBox<T>? = null
    @Volatile var acquisitionFailed = false
    @Volatile var commitBoundary = false
    @Volatile var committed = false
    @Volatile var rollbackBeforeCommitConfirmation = false

    fun committedResult(): ResultBox<T>? = if (committed) result else null

    fun isCommitAbort(exception: Throwable): Boolean =
        !committed && rollbackBeforeCommitConfirmation && exception.isConfirmedAbort()
}

private fun Throwable.isConfirmedAbort(): Boolean =
    causeChain().filterIsInstance<SQLException>().any { it.sqlState == "40001" || it.sqlState == "40P01" }
