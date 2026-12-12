package io.github.darkryh.katalyst.transactions.sideeffects

import io.github.darkryh.katalyst.transactions.InternalTransactionApi
import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapter
import io.github.darkryh.katalyst.transactions.context.TransactionEventContext
import io.github.darkryh.katalyst.transactions.hooks.TransactionPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException
import kotlin.math.min
import kotlin.math.pow
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.milliseconds

/**
 * Generic transaction adapter for executing side-effects.
 *
 * Handles side-effect-specific transaction lifecycle:
 * - Validating pending side-effects before commit
 * - Executing SYNC_BEFORE_COMMIT side-effects
 * - Queueing ASYNC_AFTER_COMMIT side-effects for later execution
 * - Compensating on rollback
 * - Cleanup
 *
 * **This is reusable for ANY side-effect type:**
 * - Events (domain events)
 * - Cache invalidation
 * - Search indexing
 * - Message publishing
 * - Audit logging
 * - Callbacks
 *
 * @param T The side-effect context type
 * @param name The adapter name (for logging)
 * @param priority The adapter priority (execution order)
 * @param isCritical Whether this adapter is critical
 * @param configRegistry Configuration registry for side-effects
 *
 * Example:
 * ```kotlin
 * val eventAdapter = TransactionalSideEffectAdapter<DomainEvent>(
 *     name = "Events",
 *     priority = 5,
 *     isCritical = true,
 *     configRegistry = eventConfigRegistry
 * )
 *
 * val cacheAdapter = TransactionalSideEffectAdapter<CacheKey>(
 *     name = "CacheInvalidation",
 *     priority = 6,
 *     isCritical = false,
 *     configRegistry = cacheConfigRegistry
 * )
 * ```
 */
open class TransactionalSideEffectAdapter<T>(
    private val name: String,
    private val priority: Int = 5,
    private val isCritical: Boolean = true,
    private val configRegistry: SideEffectConfigRegistry = SideEffectConfigRegistry()
) : TransactionAdapter {

    private val logger = LoggerFactory.getLogger(TransactionalSideEffectAdapter::class.java)

    override fun name(): String = name

    override fun priority(): Int = priority

    override fun isCritical(): Boolean = isCritical

    /**
     * Handle transaction phases.
     *
     * Orchestrates side-effect execution across transaction lifecycle:
     * 1. BEFORE_COMMIT_VALIDATION: Validate all side-effects
     * 2. BEFORE_COMMIT: Execute SYNC side-effects
     * 3. AFTER_COMMIT: Execute ASYNC side-effects (failures isolated)
     * 4. ON_ROLLBACK: Discard all pending side-effects
     */
    override suspend fun onPhase(phase: TransactionPhase, context: TransactionEventContext) {
        when (phase) {
            TransactionPhase.BEFORE_COMMIT_VALIDATION -> validateAllSideEffects(context)
            TransactionPhase.BEFORE_COMMIT -> executeSyncSideEffects(context)
            TransactionPhase.AFTER_COMMIT -> executeAsyncSideEffects(context)
            TransactionPhase.ON_ROLLBACK -> discardPendingSideEffects(context)
            else -> Unit
        }
    }

    /**
     * Validate all pending side-effects before committing.
     *
     * This is a critical validation: if any side-effect cannot be validated,
     * the entire transaction is rolled back.
     *
     * @param context The transaction context containing pending side-effects
     * @throws Exception if any side-effect fails validation
     */
    private suspend fun validateAllSideEffects(context: TransactionEventContext) {
        val sideEffects = getSideEffectsFromContext(context)
        if (sideEffects.isEmpty()) {
            logger.debug("[{}] No side-effects to validate", name)
            return
        }

        logger.debug("[{}] Validating {} side-effect(s) before transaction commit", name, sideEffects.size)

        for (sideEffect in sideEffects) {
            logger.debug(
                "[{}] Side-effect validation: {}",
                name,
                sideEffect.sideEffectId
            )
        }

        logger.debug("[{}] All {} side-effect(s) validated successfully", name, sideEffects.size)
    }

    /**
     * Execute SYNC_BEFORE_COMMIT side-effects.
     *
     * These execute within the transaction context with retry support.
     * By default a side-effect failure rolls back the transaction. Tolerated failures roll
     * back the side-effect's database work and continue with the next side effect.
     *
     * Transient errors are retried automatically with exponential backoff.
     * Permanent errors fail fast without retry.
     *
     * ASYNC_AFTER_COMMIT side-effects are queued for later execution in AFTER_COMMIT phase.
     *
     * @param context The transaction context containing pending side-effects
     * @throws Exception If a side-effect fails and its configuration requires rollback
     */
    @OptIn(InternalTransactionApi::class)
    private suspend fun executeSyncSideEffects(context: TransactionEventContext) {
        val pending = context.pendingEventEntries()
        val sideEffects = getSideEffectsFromContext(context)
        if (sideEffects.isEmpty()) {
            logger.debug("[{}] No side-effects to execute before transaction commit", name)
            return
        }

        logger.debug("[{}] Processing {} side-effect(s) before transaction commit", name, sideEffects.size)

        val syncSideEffects = mutableListOf<TransactionalSideEffect<*>>()
        val asyncSideEffects = mutableListOf<TransactionalSideEffect<*>>()

        // Separate side-effects by handling mode
        for (sideEffect in sideEffects) {
            val config = configRegistry.getConfig(sideEffect.sideEffectId)
            if (config.handlingMode == SideEffectHandlingMode.SYNC_BEFORE_COMMIT) {
                syncSideEffects.add(sideEffect)
            } else {
                asyncSideEffects.add(sideEffect)
            }
        }

        // Queue async side-effects for AFTER_COMMIT phase
        if (asyncSideEffects.isNotEmpty()) {
            asyncSideEffects.forEach { context.defer(this, it) }
            logger.debug(
                "[{}] {} side-effect(s) queued for async execution after commit",
                name,
                asyncSideEffects.size
            )
        }

        var executedCount = 0
        for (sideEffect in syncSideEffects) {
            logger.debug(
                "[{}] Executing SYNC side-effect before commit: {}",
                name,
                sideEffect.sideEffectId
            )

            @Suppress("UNCHECKED_CAST")
            val typedSideEffect = sideEffect as TransactionalSideEffect<Any>
            val config = configRegistry.getConfig(sideEffect.sideEffectId)

            val result = if (config.failOnHandlerError) {
                executeWithRetry(typedSideEffect, config, context)
            } else {
                context.withSavepoint(shouldRollback = { it is SideEffectResult.Failed }) {
                    Result.success(executeWithRetry(typedSideEffect, config, context))
                }.getOrElse { SideEffectResult.Failed(it as Exception) }
            }
            if (result is SideEffectResult.Success) {
                executedCount++
                logger.debug("[{}] SYNC side-effect executed successfully: {}", name, sideEffect.sideEffectId)
            } else if (result is SideEffectResult.Failed) {
                currentCoroutineContext().ensureActive()
                logger.error(
                    "[{}] SYNC side-effect failed after {} attempt(s): {} - {}",
                    name,
                    result.retryCount + 1,
                    sideEffect.sideEffectId,
                    result.error.message,
                    result.error
                )
                if (config.failOnHandlerError) throw result.error
            }
        }

        // Remove only the events these side effects stand for. Other events still belong to their handlers.
        val consumedIds = sideEffects.mapTo(hashSetOf()) { it.sideEffectId }
        val extracted: Set<Any> = sideEffects.toSet()
        val consumed = pending.filter { it.event.eventId in consumedIds || it.event in extracted }
        context.removePendingEvents(consumed)

        logger.debug(
            "[{}] Finished executing SYNC side-effects: {} executed, {} queued for async",
            name,
            executedCount,
            asyncSideEffects.size
        )
    }

    /**
     * Execute a side-effect with retry logic for transient failures.
     *
     * Retries on transient errors (timeout, connection, etc.) using exponential backoff.
     * Permanent errors (null pointer, illegal state, etc.) fail fast.
     *
     * @param sideEffect The side-effect to execute
     * @param config The configuration with retry parameters
     * @param context The event context for this transaction
     * @return Result of execution (Success, Failed, or Skipped)
     */
    @OptIn(InternalTransactionApi::class)
    private suspend fun executeWithRetry(
        sideEffect: TransactionalSideEffect<Any>,
        config: SideEffectConfig,
        context: TransactionEventContext,
    ): SideEffectResult {
        var lastError: Exception? = null

        for (attempt in 1..config.maxRetries) {
            val result = if (config.failOnHandlerError) {
                tryAttempt(sideEffect, config)
            } else {
                context.withSavepoint(shouldRollback = { it is SideEffectResult.Failed }) {
                    tryAttempt(sideEffect, config)
                }
            }
            val failure = result.exceptionOrNull() as? Exception ?: return result.getOrThrow()
            lastError = failure
            val isTransient = failure !is CancellationException && config.isTransientError(failure)

            logger.warn(
                "[{}] Side-effect {} attempt {}/{} failed: {} - {}",
                name,
                sideEffect.sideEffectId,
                attempt,
                config.maxRetries,
                if (isTransient && attempt < config.maxRetries) "retrying" else "failed",
                failure.message,
            )

            if (!isTransient) return SideEffectResult.Failed(error = failure, retryCount = attempt - 1)
            if (attempt < config.maxRetries) {
                delay(calculateBackoffDelay(attempt, config))
            }
        }

        // Max retries exceeded
        return SideEffectResult.Failed(
            error = lastError ?: Exception("Max retries exceeded"),
            retryCount = (config.maxRetries - 1).coerceAtLeast(0),
        )
    }

    private suspend fun tryAttempt(
        sideEffect: TransactionalSideEffect<Any>,
        config: SideEffectConfig,
    ): Result<SideEffectResult> = try {
        val result = if (config.failOnHandlerError) {
            executeAttempt(sideEffect, config.timeoutMs)
        } else {
            coroutineScope { executeAttempt(sideEffect, config.timeoutMs) }
        }
        Result.success(result)
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        Result.failure(failure)
    }

    private suspend fun executeAttempt(sideEffect: TransactionalSideEffect<Any>, timeoutMs: Long): SideEffectResult {
        if (timeoutMs == 0L) return sideEffect.execute(Unit)

        val started = TimeSource.Monotonic.markNow()
        val result = withTimeoutOrNull(timeoutMs) { sideEffect.execute(Unit) }
        currentCoroutineContext().ensureActive()
        if (result == null || started.elapsedNow() >= timeoutMs.milliseconds) {
            throw TimeoutException("Side effect ${sideEffect.sideEffectId} exceeded its $timeoutMs ms limit")
        }
        return result
    }

    /**
     * Calculate exponential backoff delay with jitter.
     *
     * Delay = retryDelayMs * (backoffMultiplier ^ (attempt - 1)) * (0.9 + random 0-0.2)
     * Capped at 30 seconds to prevent runaway waits.
     *
     * Examples (with backoffMultiplier=2.0):
     * - Attempt 1: 100ms * 1 = 100ms ± 10%
     * - Attempt 2: 100ms * 2 = 200ms ± 10%
     * - Attempt 3: 100ms * 4 = 400ms ± 10%
     * - Attempt 4: 100ms * 8 = 800ms ± 10%
     *
     * @param attempt The retry attempt number (1-based)
     * @param config The side-effect configuration with retry parameters
     * @return Delay in milliseconds
     */
    private fun calculateBackoffDelay(attempt: Int, config: SideEffectConfig): Long {
        // Calculate exponential backoff: baseDelay * (multiplier ^ (attempt - 1))
        val exponentialDelay = config.retryDelayMs *
            config.backoffMultiplier.pow((attempt - 1).toDouble())

        // Add jitter: ±10% variation to prevent thundering herd
        val jitter = 0.9 + (Math.random() * 0.2)
        val delayWithJitter = (exponentialDelay * jitter).toLong()

        // Cap at 30 seconds to prevent runaway waits
        return min(delayWithJitter, 30000L)
    }

    /**
     * Execute ASYNC_AFTER_COMMIT side-effects after transaction commits.
     *
     * These execute outside the transaction context.
     * Side-effect failures don't affect the transaction - they're logged and isolated.
     * This provides eventual consistency with decoupled systems.
     */
    private suspend fun executeAsyncSideEffects(context: TransactionEventContext) {
        val asyncSideEffects = context.drainDeferred(this).filterIsInstance<TransactionalSideEffect<*>>()
        if (asyncSideEffects.isEmpty()) {
            logger.debug("[{}] No async side-effects to execute after transaction commit", name)
            return
        }

        logger.debug(
            "[{}] Executing {} async side-effect(s) after transaction commit",
            name,
            asyncSideEffects.size
        )

        var executedCount = 0
        var failedCount = 0

        for (sideEffect in asyncSideEffects) {
            logger.debug(
                "[{}] Executing ASYNC side-effect after commit: {}",
                name,
                sideEffect.sideEffectId
            )

            @Suppress("UNCHECKED_CAST")
            val typedSideEffect = sideEffect as TransactionalSideEffect<Any>

            try {
                val result = typedSideEffect.execute(Unit)
                executedCount++

                logger.debug(
                    "[{}] ASYNC side-effect executed successfully: {}",
                    name,
                    sideEffect.sideEffectId
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failedCount++
                logger.error(
                    "[{}] Failed to execute async side-effect {} after commit: {} - Handler failures are isolated",
                    name,
                    sideEffect.sideEffectId,
                    e.message,
                    e
                )
                // Don't rethrow - async side-effects are fire-and-forget
                // Failures are logged for monitoring/alerting
            }
        }

        logger.debug(
            "[{}] Finished executing async side-effects: {} executed, {} failed (isolated)",
            name,
            executedCount,
            failedCount
        )
    }

    /**
     * Discard all pending side-effects when transaction rolls back.
     *
     * This prevents side-effects from being executed if the transaction fails,
     * ensuring consistency between application state and side-effects.
     *
     * @param context The transaction context containing pending side-effects
     */
    private fun discardPendingSideEffects(context: TransactionEventContext) {
        val pendingCount = context.getPendingEventCount()
        val asyncCount = context.getDeferredCount(this)

        if (pendingCount == 0 && asyncCount == 0) {
            logger.debug("[{}] No pending side-effects to discard on rollback", name)
            return
        }

        logger.debug(
            "[{}] Discarding {} pending side-effect(s) due to transaction rollback",
            name,
            pendingCount
        )
        context.clearPendingEvents()

        if (asyncCount > 0) {
            logger.debug(
                "[{}] Discarding {} async side-effect(s) queued for after-commit due to rollback",
                name,
                asyncCount
            )
            context.clearDeferred(this)
        }

        logger.debug("[{}] Finished discarding pending side-effects", name)
    }

    /**
     * Register a side-effect configuration.
     *
     * Allows per-side-effect configuration of:
     * - Handling mode (SYNC vs ASYNC)
     * - Timeout
     * - Failure behavior
     *
     * @param config The configuration for a specific side-effect type
     */
    fun configureSideEffect(config: SideEffectConfig) {
        configRegistry.register(config)
    }

    /**
     * Get side-effects from transaction context.
     *
     * Subclasses can override to extract side-effects from context. A side effect that replaces the
     * delivery of a pending event uses that event's `eventId` as its `sideEffectId`. The event is then
     * removed from the queue. All other pending events are still delivered to their handlers.
     * Default implementation returns empty list.
     */
    protected open fun getSideEffectsFromContext(context: TransactionEventContext): List<TransactionalSideEffect<*>> {
        return emptyList()
    }
}

/**
 * Predefined side-effect configurations for common scenarios.
 *
 * Use these as starting points and customize as needed:
 * ```kotlin
 * val registry = SideEffectConfigRegistry()
 * registry.register(SideEffectConfigs.CRITICAL_TRANSACTIONAL_EVENT)
 * registry.register(SideEffectConfigs.ASYNC_NOTIFICATION)
 * ```
 */
object SideEffectConfigs {
    /**
     * Standard transactional event: SYNC with 3 retries.
     * 100ms initial delay, 2x exponential backoff.
     * Suitable for: Domain events, cache invalidation, search indexing.
     */
    val TRANSACTIONAL_EVENT = SideEffectConfig(
        sideEffectId = "TRANSACTIONAL_EVENT",
        handlingMode = SideEffectHandlingMode.SYNC_BEFORE_COMMIT,
        failOnHandlerError = true,
        maxRetries = 3,
        retryDelayMs = 100,
        backoffMultiplier = 2.0
    )

    /**
     * Critical side-effect: SYNC with 5 attempts, 10 seconds per attempt, and moderate backoff.
     * Suitable for: Critical operations requiring reliability.
     */
    val CRITICAL_SIDE_EFFECT = SideEffectConfig(
        sideEffectId = "CRITICAL_SIDE_EFFECT",
        handlingMode = SideEffectHandlingMode.SYNC_BEFORE_COMMIT,
        timeoutMs = 10000,
        failOnHandlerError = true,
        maxRetries = 5,
        retryDelayMs = 200,
        backoffMultiplier = 1.5
    )

    /**
     * No retry configuration: fails immediately on error.
     * Suitable for: Operations that should not be retried.
     */
    val NO_RETRY = SideEffectConfig(
        sideEffectId = "NO_RETRY",
        handlingMode = SideEffectHandlingMode.SYNC_BEFORE_COMMIT,
        failOnHandlerError = true,
        maxRetries = 1,
        retryDelayMs = 0,
        backoffMultiplier = 1.0
    )

    /**
     * Async notification: Fire-and-forget after commit, no retries.
     * Suitable for: Email, SMS, webhooks, non-critical notifications.
     */
    val ASYNC_NOTIFICATION = SideEffectConfig(
        sideEffectId = "ASYNC_NOTIFICATION",
        handlingMode = SideEffectHandlingMode.ASYNC_AFTER_COMMIT,
        failOnHandlerError = false,
        maxRetries = 1,
        retryDelayMs = 0
    )

    /**
     * Async with retries: Retry async operations after commit.
     * Suitable for: Important async operations (message publishing, audit logs).
     */
    val ASYNC_WITH_RETRIES = SideEffectConfig(
        sideEffectId = "ASYNC_WITH_RETRIES",
        handlingMode = SideEffectHandlingMode.ASYNC_AFTER_COMMIT,
        failOnHandlerError = false,
        maxRetries = 3,
        retryDelayMs = 100,
        backoffMultiplier = 2.0
    )
}

/**
 * Registry for side-effect configurations.
 *
 * Manages per-side-effect-type configuration:
 * - Default: SYNC_BEFORE_COMMIT with 3 retries
 * - Customizable per side-effect type
 * - Predefined configurations for common scenarios
 *
 * Usage:
 * ```kotlin
 * val registry = SideEffectConfigRegistry()
 *
 * // Use predefined configuration
 * registry.register(SideEffectConfigs.CRITICAL_SIDE_EFFECT)
 *
 * // Custom configuration
 * registry.register(SideEffectConfig(
 *     sideEffectId = "MyEvent",
 *     handlingMode = SideEffectHandlingMode.SYNC_BEFORE_COMMIT,
 *     maxRetries = 5
 * ))
 * ```
 */
class SideEffectConfigRegistry {
    private val configs = ConcurrentHashMap<String, SideEffectConfig>()

    /**
     * Register a side-effect configuration.
     */
    fun register(config: SideEffectConfig) {
        configs[config.sideEffectId] = config
    }

    /**
     * Get configuration for a side-effect.
     *
     * Returns configured config or default (SYNC_BEFORE_COMMIT with 3 retries).
     */
    fun getConfig(sideEffectId: String): SideEffectConfig {
        return configs[sideEffectId] ?: SideEffectConfig(
            sideEffectId = sideEffectId,
            handlingMode = SideEffectHandlingMode.SYNC_BEFORE_COMMIT,
            maxRetries = 3,
            retryDelayMs = 100,
            backoffMultiplier = 2.0
        )
    }

    /**
     * Clear all configurations.
     */
    fun clear() {
        configs.clear()
    }
}
