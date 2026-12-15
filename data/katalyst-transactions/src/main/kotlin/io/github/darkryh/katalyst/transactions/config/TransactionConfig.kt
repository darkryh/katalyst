package io.github.darkryh.katalyst.transactions.config

import io.github.darkryh.katalyst.transactions.manager.shouldRetryException
import kotlin.reflect.KClass
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.toDuration

/**
 * Strategy for calculating backoff delay between retries.
 *
 * Different backoff strategies handle transient failures differently:
 * - EXPONENTIAL: Good for distributed systems, prevents thundering herd
 * - LINEAR: Simpler, predictable delays
 * - IMMEDIATE: No delay, for retries that should happen immediately
 */
enum class BackoffStrategy {
    /**
     * Exponential backoff: 1s, 2s, 4s, 8s, 16s, ...
     *
     * Good for:
     * - Database deadlock recovery
     * - Network timeouts
     * - High contention scenarios
     */
    EXPONENTIAL,

    /**
     * Linear backoff: 1s, 2s, 3s, 4s, 5s, ...
     *
     * Good for:
     * - Predictable scenarios
     * - Testing
     * - Simple transient errors
     */
    LINEAR,

    /**
     * Immediate retry with no delay.
     *
     * Good for:
     * - Lock acquisition
     * - Quick circuit breaker recovery
     * - Optimistic retries
     */
    IMMEDIATE
}

/**
 * Retry policy for transactions.
 *
 * Controls how failed transactions are retried with backoff strategies
 * and exception filtering.
 *
 * **Usage:**
 * ```kotlin
 * val policy = RetryPolicy(
 *     maxRetries = 3,
 *     backoffStrategy = BackoffStrategy.EXPONENTIAL,
 *     initialDelayMs = 1000,
 *     maxDelayMs = 30000
 * )
 *
 * transactionManager.transaction(
 *     config = TransactionConfig(retryPolicy = policy)
 * ) {
 *     // Will retry up to 3 times on transient errors
 * }
 * ```
 */
data class RetryPolicy(
    /**
     * Maximum number of retries after initial attempt.
     *
     * Total attempts = maxRetries + 1 (initial attempt)
     *
     * Default: 3 (so 4 total attempts)
     */
    val maxRetries: Int = 3,

    /**
     * Strategy for calculating backoff delay between retries.
     *
     * Default: EXPONENTIAL (prevents thundering herd)
     */
    val backoffStrategy: BackoffStrategy = BackoffStrategy.EXPONENTIAL,

    /**
     * Initial delay for first retry in milliseconds.
     *
     * Default: 1000ms (1 second)
     */
    val initialDelayMs: Long = 1000,

    /**
     * Maximum delay between retries in milliseconds.
     *
     * Prevents delays from growing unbounded with exponential backoff.
     *
     * Default: 30000ms (30 seconds)
     */
    val maxDelayMs: Long = 30000,

    /**
     * Add randomness to backoff delay to prevent thundering herd.
     *
     * Applied as a percentage: 0.1 = ±10% variance
     *
     * Default: 0.1 (10% jitter)
     */
    val jitterFactor: Double = 0.1,

    /**
     * Additional exception classes eligible for retry. By default only verified
     * transaction aborts and transient connection acquisition failures are retried.
     */
    val retryableExceptions: Set<KClass<out Exception>> = emptySet(),

    /**
     * Exceptions that should NOT be retried.
     *
     * Permanent errors that won't succeed on retry:
     * - Validation errors
     * - Authentication failures
     * - Data integrity violations
     *
     * Default: Validation, Authentication, DataIntegrityViolation
     */
    val nonRetryableExceptions: Set<KClass<out Exception>> = setOf(
        java.lang.IllegalArgumentException::class,
        java.lang.SecurityException::class
    ),

    /**
     * Explicit opt-in that wins over every default retry rule except cancellation.
     * Receives the original failure when another attempt is available.
     */
    val retryIf: ((Throwable) -> Boolean)? = null,

    /**
     * Optional upper bound on elapsed time from root entry to starting any retry.
     * This includes earlier attempts and waits. An active attempt has its own timeout.
     */
    val retryWindowMs: Long? = null,

    /**
     * Apply failure-specific limits. Checkout gets up to three slower retries (1, 2 and 4 s
     * with 10% jitter). Other retries must start within 500 ms. [maxRetries] and
     * [retryWindowMs] remain upper bounds across the whole operation.
     */
    val automaticTiming: Boolean = false,
) {
    init {
        require(maxRetries in 0 until Int.MAX_VALUE) { "maxRetries must be nonnegative and leave room for the initial attempt" }
        require(initialDelayMs >= 0 && maxDelayMs >= 0) { "Retry delays must be nonnegative" }
        require(jitterFactor in 0.0..1.0) { "jitterFactor must be in [0, 1]" }
        require(retryWindowMs == null || retryWindowMs > 0) { "retryWindowMs must be positive" }
    }

    companion object {
        /** Framework defaults. Confirmed aborts use short waits, checkout failures use the slower schedule. */
        fun automatic(): RetryPolicy = RetryPolicy(
            maxRetries = 6,
            initialDelayMs = 5,
            maxDelayMs = 80,
            jitterFactor = 0.5,
            automaticTiming = true,
        )

        /** Never replay a transaction block. */
        fun disabled(): RetryPolicy = RetryPolicy(maxRetries = 0)

        private val checkout = RetryPolicy()
    }

    /** Keep one shared attempt count across failures. An explicit limit can always reduce it. */
    internal fun forFailure(acquisitionFailed: Boolean): RetryPolicy =
        if (acquisitionFailed && automaticTiming) checkout else this

    internal fun windowMillis(acquisitionFailed: Boolean): Long? =
        if (automaticTiming && !acquisitionFailed) minOf(retryWindowMs ?: 500L, 500L) else retryWindowMs

    internal fun delayMillis(attempt: Int, random: Double = kotlin.random.Random.nextDouble()): Long {
        if (initialDelayMs == 0L || backoffStrategy == BackoffStrategy.IMMEDIATE) return 0
        val multiplier = when (backoffStrategy) {
            BackoffStrategy.IMMEDIATE -> 0L
            BackoffStrategy.LINEAR -> attempt + 1L
            BackoffStrategy.EXPONENTIAL -> if (attempt >= 63) Long.MAX_VALUE else 1L shl attempt
        }
        val base = if (multiplier > maxDelayMs / initialDelayMs) maxDelayMs else multiplier * initialDelayMs
        if (jitterFactor == 0.0) return base
        return (base * (1 + (random * 2 - 1) * jitterFactor)).toLong().coerceIn(0, maxDelayMs)
    }
}

/**
 * Severity used for transaction exception logging.
 */
enum class TransactionExceptionSeverity {
    INFO,
    WARN,
    ERROR
}

/**
 * Classifies non-retryable transaction exceptions into log severity levels.
 *
 * The classifier is used only when a transaction attempt is not retried.
 */
fun interface TransactionExceptionSeverityClassifier {
    /**
     * @param exception The failure thrown by the transaction.
     * @param config Active transaction config.
     */
    fun classify(
        exception: Exception,
        config: TransactionConfig
    ): TransactionExceptionSeverity
}

/**
 * Default severity classifier for transaction failures.
 *
 * Classification policy:
 * - Retryable/transient/infrastructure failures -> ERROR
 * - Explicit non-retryable policy exceptions -> WARN
 * - Built-in known Katalyst expected/business exceptions -> WARN
 * - Conventional application business exceptions -> WARN
 * - Configured expected business exception types -> WARN
 * - Unknown exceptions -> ERROR
 */
object DefaultTransactionExceptionSeverityClassifier : TransactionExceptionSeverityClassifier {
    /**
     * Explicit built-in allowlist for Katalyst exceptions considered expected/business failures.
     *
     * Kept as FQCN strings to avoid cross-module compile/runtime coupling from transactions module.
     */
    private val knownKatalystExpectedExceptionNames = setOf(
        "io.github.darkryh.katalyst.events.bus.validation.EventPublishingValidationException",
        "io.github.darkryh.katalyst.events.exception.EventValidationException",
        "io.github.darkryh.katalyst.scheduler.exception.SchedulerValidationException"
    )

    private val expectedBusinessNameSuffixes = listOf(
        "BadRequestException",
        "BusinessException",
        "ConflictException",
        "DomainException",
        "ForbiddenException",
        "NotFoundException",
        "UnauthorizedException",
        "ValidationException"
    )

    override fun classify(
        exception: Exception,
        config: TransactionConfig
    ): TransactionExceptionSeverity {
        val retryPolicy = config.retryPolicy

        // A user predicate controls real attempts only. Logging can classify failures even after exhaustion.
        val defaultRetryRules = if (retryPolicy.retryIf == null) retryPolicy else retryPolicy.copy(retryIf = null)
        if (shouldRetryException(exception, defaultRetryRules, attempt = 0, maxAttempts = 2)) {
            return TransactionExceptionSeverity.ERROR
        }

        if (matchesAny(exception, retryPolicy.nonRetryableExceptions)) {
            return TransactionExceptionSeverity.WARN
        }

        if (isKnownKatalystExpectedException(exception) ||
            hasExpectedBusinessExceptionName(exception) ||
            matchesAny(exception, config.expectedBusinessExceptions)
        ) {
            return TransactionExceptionSeverity.WARN
        }

        return TransactionExceptionSeverity.ERROR
    }

    private fun isKnownKatalystExpectedException(exception: Exception): Boolean =
        exception.causeChain().any { throwable ->
            throwable.classHierarchyNames().any { it in knownKatalystExpectedExceptionNames }
        }

    private fun hasExpectedBusinessExceptionName(exception: Exception): Boolean =
        exception.causeChain().any { throwable ->
            throwable.classHierarchyNames().any { className ->
                expectedBusinessNameSuffixes.any(className::endsWith)
            }
        }

    private fun matchesAny(
        throwable: Throwable,
        types: Set<KClass<out Exception>>
    ): Boolean =
        throwable.causeChain().any { cause -> cause is Exception && types.any { it.isInstance(cause) } }

    private fun Throwable.causeChain(): Sequence<Throwable> =
        generateSequence(this) { it.cause }

    private fun Throwable.classHierarchyNames(): Sequence<String> = sequence {
        var cursor: Class<*>? = this@classHierarchyNames::class.java
        while (cursor != null) {
            yield(cursor.name)
            cursor.interfaces.forEach { yield(it.name) }
            cursor = cursor.superclass
        }
    }
}

/**
 * Isolation level for transaction execution.
 *
 * Determines how concurrent transactions interact:
 * - READ_UNCOMMITTED: Lowest isolation, highest performance
 * - READ_COMMITTED: Prevents dirty reads (most common)
 * - REPEATABLE_READ: Prevents dirty and non-repeatable reads
 * - SERIALIZABLE: Highest isolation, lowest performance
 */
enum class TransactionIsolationLevel {
    /**
     * READ_UNCOMMITTED:
     * - Transaction can read uncommitted changes from other transactions
     * - Allows dirty reads
     * - Highest performance, lowest isolation
     */
    READ_UNCOMMITTED,

    /**
     * READ_COMMITTED (DEFAULT):
     * - Transaction can only read committed changes
     * - Prevents dirty reads
     * - Good balance of performance and isolation
     */
    READ_COMMITTED,

    /**
     * REPEATABLE_READ:
     * - Prevents dirty reads and non-repeatable reads
     * - Snapshots data for duration of transaction
     * - Better isolation, slightly lower performance
     */
    REPEATABLE_READ,

    /**
     * SERIALIZABLE:
     * - Highest isolation level
     * - Transactions execute as if they were serial
     * - Prevents all anomalies
     * - Lowest performance, highest isolation
     */
    SERIALIZABLE
}

/**
 * Configuration for transaction execution.
 *
 * Controls timeout, retry behavior, and isolation level for transactions.
 *
 * **Usage:**
 * ```kotlin
 * val config = TransactionConfig(
 *     timeout = 30.seconds,
 *     retryPolicy = RetryPolicy(maxRetries = 3),
 *     isolationLevel = TransactionIsolationLevel.READ_COMMITTED
 * )
 *
 * transactionManager.transaction(config = config) {
 *     // Transaction with custom timeout, retry, and isolation
 * }
 * ```
 */
data class TransactionConfig(
    /**
     * Maximum duration for transaction execution.
     *
     * If transaction exceeds this duration, it's cancelled with TimeoutException.
     *
     * Default: 30 seconds
     */
    val timeout: Duration = 30.toDuration(DurationUnit.SECONDS),

    /**
     * Retry policy for failed transactions.
     *
     * Defines how many times to retry and with what backoff strategy.
     *
     * Default: automatic timing for confirmed aborts and transient checkout failures
     */
    val retryPolicy: RetryPolicy = RetryPolicy.automatic(),

    /**
     * Isolation level for the transaction.
     *
     * The default, `null`, inherits the connection's isolation level, typically configured via
     * `database.transactionIsolation`. Every enum value is an explicit override for a root
     * transaction, including [TransactionIsolationLevel.READ_COMMITTED].
     *
     * A joined transaction keeps the existing isolation level. The manager logs a warning
     * if the joined call requests a different level.
     */
    val isolationLevel: TransactionIsolationLevel? = null,

    /**
     * Exception types that represent expected business failures for this application.
     *
     * This is used only for log severity classification and does not alter retry behavior.
     */
    val expectedBusinessExceptions: Set<KClass<out Exception>> = emptySet(),

    /**
     * Enables verbose transaction phase logging (phase transitions, per-adapter execution details).
     *
     * This flag only affects transaction internals and does not change global application logging.
     * Disable this in high-throughput environments to reduce log overhead.
     *
     * Default: true
     */
    val phaseLoggingEnabled: Boolean = true,

    /**
     * Classifier that determines log severity for non-retryable transaction failures.
     *
     * Default behavior:
     * - expected business failures -> WARN
     * - infrastructure/unexpected failures -> ERROR
     */
    val exceptionSeverityClassifier: TransactionExceptionSeverityClassifier =
        DefaultTransactionExceptionSeverityClassifier,

    /** Optional logical write key. Matching roots on this manager queue before opening a JDBC
     * transaction. This coordinates one process only and never replaces database constraints. */
    val serializationKey: String? = null,
) {
    init {
        require(serializationKey == null || serializationKey.isNotBlank()) { "serializationKey must not be blank" }
    }
}
