# Transactions

The `katalyst-transactions` module provides transactional execution for services, with
configurable timeouts, retry, and isolation. It also coordinates with the event bus so events
published inside a transaction are held until its block completes: handlers run just before the commit
by default, or after it for event types set to `ASYNC_AFTER_COMMIT`. The transaction manager is
injected into every `Service`.

For usage in context, see [Define tables and repositories](../how-to/define-tables-and-repositories.md)
and [Publish and handle events](../how-to/publish-and-handle-events.md).

## Service transaction helpers

`Service` exposes the transaction manager and three suspend helpers. All run their block in a
managed transaction; an exception rolls everything back.

```kotlin
// The injected manager
val transactionManager: DatabaseTransactionManager

suspend fun <T> transaction(
    workflowId: String? = null,
    config: TransactionConfig? = null,
    block: suspend Transaction.() -> T
): T

suspend fun <T> workflowTransaction(
    workflowId: String? = null,
    config: TransactionConfig? = null,
    block: suspend Transaction.() -> T
): T

suspend fun <T> currentTransaction(block: suspend Transaction.() -> T): T
```

```kotlin
class AuthService(private val repository: AuthAccountRepository) : Service {
    suspend fun activate(id: Long) = transaction {
        val account = repository.findById(id)
        repository.save(account.copy(status = "active"))
    }
}
```

- `transaction` — the standard entry point. Begins (or joins) a transaction, commits on
  success, rolls back on failure.
- `workflowTransaction` — a transaction tied to a workflow id, for multi-step operations
  tracked across phases.
- `currentTransaction` — runs the block within the transaction already in progress on the
  current context.

You can also call `transactionManager.transaction { … }` directly; the helpers are
conveniences.

## TransactionConfig

Passed to any helper to tune a single transaction.

| Field | Type | Default | Meaning |
|-------|------|---------|---------|
| `timeout` | `Duration` | 30 s | Real-time timeout for each JDBC attempt. |
| `serializationKey` | `String?` | `null` | Serialize attempts for one record on this manager. |
| `retryPolicy` | `RetryPolicy` | `RetryPolicy.automatic()` | How failed transactions retry. |
| `isolationLevel` | `TransactionIsolationLevel?` | `null` | Inherits the connection’s isolation by default. An explicit level overrides it for a root transaction. |
| `expectedBusinessExceptions` | `Set<KClass<out Exception>>` | empty | Treated as expected failures for log-severity purposes only; does not change retry behavior. |
| `phaseLoggingEnabled` | `Boolean` | `true` | Verbose phase/adapter logging for this transaction. |

```kotlin
import kotlin.time.Duration.Companion.seconds

suspend fun chargeOnce() = transaction(
    config = TransactionConfig(
        timeout = 10.seconds,
        isolationLevel = TransactionIsolationLevel.SERIALIZABLE
    )
) { /* … */ }
```

## RetryPolicy

Use `transaction { … }` without choosing a profile. Katalyst selects timing from
the failure and the stage of the transaction. Each retry starts a fresh transaction.

| Failure | Default response |
|---|---|
| Confirmed serialization abort or deadlock (`40001`, `40P01`) | Up to six retries with 5 ms initial delay, exponential growth, 50% jitter and an 80 ms cap. Retries must start within 500 ms of entry. |
| Transient connection checkout failure before work starts | Up to three retries with delays around 1, 2 and 4 seconds and 10% jitter. |
| Cancellation, uncertain commit, ordinary integrity violation or validation failure | Stop. |

Both schedules share one attempt counter. These bounds limit retries. An attempt
already running may finish later. The per-attempt timeout includes waiting for a
key. Blocking JDBC calls may also require driver timeouts. The delay cap applies
after jitter. `TransactionTelemetry.retries` counts extra attempts started process-wide.

For an exceptional workload, set a manager default or override one root transaction.
An explicit configuration replaces defaults. Copy the defaults to preserve phase logging.

```kotlin
import io.github.darkryh.katalyst.transactions.config.RetryPolicy

// Optional application-wide upper bounds, including checkout delays
database {
    fromConfiguration()
    retryPolicy = RetryPolicy.automatic().copy(maxRetries = 2, retryWindowMs = 200)
}

// Optional coordination for one frequently updated record
val config = transactionManager.defaultConfiguration().copy(
    serializationKey = "settings:$userId",
)
transaction(config = config) {
    // Read, validate and persist the change here.
}
```

Use `RetryPolicy.disabled()` for work that must never replay. Explicit `RetryPolicy()`
retains the earlier single exponential schedule with three retries and an initial
one-second wait. `RetryPolicy.automatic()` is the framework default.

For a frequently updated record, choose a stable key including the tenant, record type
and canonical ID. Writers using the same key on one manager take turns before checking
out a connection. Joined calls inherit the root boundary. They can omit the key or
repeat it. A keyed attempt cannot open another keyed root. The key is released before
backoff and after-commit handlers, so delivery order can differ from commit order.

Other processes, managers and unkeyed queries can still compete. Keep database constraints
and use atomic updates, version checks or database locks for cross-instance correctness.
Retry only replay-safe blocks. Keep external effects out of the block, use an outbox for
durable delivery and deduplicate at the consumer. Cancellation and ambiguous commit
outcomes cannot be opted into replay. Measure failed requests, skipped load, retry counts
and p99 together before selecting a policy.

| Field | Type | Meaning |
|-------|------|---------|
| `automaticTiming` | `Boolean` | Apply checkout timing and the 500 ms conflict window. |
| `retryWindowMs` | `Long?` | Positive retry start window in milliseconds, or null for no window. |
| `maxRetries` | `Int` | Maximum retry attempts. |
| `backoffStrategy` | `BackoffStrategy` | `IMMEDIATE`, `LINEAR`, or `EXPONENTIAL`. |
| `initialDelayMs` | `Long` | First backoff delay. |
| `maxDelayMs` | `Long` | Upper bound on backoff delay. |
| `jitterFactor` | `Double` | Randomization applied to backoff (0.0–1.0). |
| `retryableExceptions` | `Set<KClass<…>>` | Additional exception types eligible for retry. |
| `nonRetryableExceptions` | `Set<KClass<…>>` | Exception types vetoed by the default retry rules. |
| `retryIf` | `((Throwable) -> Boolean)?` | Optional predicate that opts a failure into retry. Cancellation and the attempt limit still apply. |

SQLState class `23` integrity violations
are vetoed by default. Use `retryIf` to retry a specific integrity violation. A predicate
returning `false` leaves the default rules in effect.

### Concurrent first writes

Choose what a second writer should do before opting into retries. For example,
two independent increments should both count. A PostgreSQL statement that inserts
a missing counter and increments an existing one can express that in one operation.

```sql
INSERT INTO totals (id, hits) VALUES (1, 1)
ON CONFLICT (id) DO UPDATE SET hits = totals.hits + 1
```

Run the statement inside `transaction { … }`. A concurrent writer can still cause
a serialization abort at repeatable read. The default retries that abort in a
fresh transaction. For a frequently updated row, a local serialization key can
reduce those conflicts. Keep the database operation safe across processes.

For a create-only request where a duplicate is invalid, return the conflict.
If an existing application needs to repeat a lookup after losing a race, restrict
the predicate to the specific constraint and replay the whole operation. This
example requires the PostgreSQL driver on the compile classpath.

```kotlin
import io.github.darkryh.katalyst.transactions.config.RetryPolicy
import org.postgresql.util.PSQLException

val retryUniqueRace = RetryPolicy.automatic().copy(retryIf = { failure ->
    generateSequence(failure) { it.cause }
        .take(32)
        .filterIsInstance<PSQLException>()
        .any { it.sqlState == "23505" && it.serverErrorMessage?.constraint == "accounts_email_key" }
})

suspend fun findOrCreate(email: String) = transaction(
    config = transactionManager.defaultConfiguration().copy(retryPolicy = retryUniqueRace),
) {
    accounts.findByEmail(email) ?: accounts.save(Account(id = null, email = email))
}
```

## TransactionIsolationLevel

`READ_UNCOMMITTED`, `READ_COMMITTED`, `REPEATABLE_READ`, and `SERIALIZABLE` each
override the JDBC connection’s isolation for a root transaction. With `isolationLevel = null`,
the transaction inherits the connection’s level. Katalyst’s `DatabaseConfig` defaults
`transactionIsolation` to `TRANSACTION_REPEATABLE_READ` and applies it to the pool.
Override it with `database.transactionIsolation` in `application.yaml`.

A nested `transaction { … }` joins the open Katalyst transaction for the same Exposed database
and keeps its isolation level. The manager logs a warning if the nested call explicitly requests
a different level. A manager for another database opens its own transaction and runs its own
adapters. Its commit or rollback is independent of the outer transaction.

## DatabaseTransactionManager

The implementation of `TransactionManager`, injected into services.

| Member | Purpose |
|--------|---------|
| `transaction(workflowId, config, block)` | Run a block transactionally. |
| `addAdapter(adapter)` / `removeAdapter(adapter)` | Register/unregister a `TransactionAdapter`. |
| `getAdapterCount()` | Number of registered adapters. |

### Transaction adapters

A `TransactionAdapter` participates in transaction phases — for example, the event bus
registers one so publishing defers to commit. Phases are modeled by `TransactionPhase`, and
`TransactionPhaseTracer` / `TransactionPhaseEvent` expose phase tracing. The persistence and
events modules register their adapters automatically; you rarely implement one directly.

## Exceptions

| Exception | Meaning |
|-----------|---------|
| `TransactionFailedException` | The transaction failed and will not be retried. |
| `TransactionTimeoutException` | The transaction exceeded its `timeout`. |
| `DeadlockException` | A database deadlock was detected. |
| `TransientException` | A retryable, transient failure. |

Log severity for non-retryable failures is decided by a
`TransactionExceptionSeverityClassifier` (`INFO`, `WARN`, `ERROR`); the default classifier
logs expected business failures at `WARN` and unexpected ones at `ERROR`.

## See also

- [Persistence](persistence.md) — repositories and `SqlExecutor`.
- [Events](events.md) — transaction-aware publishing.
- [DI & auto-wiring](di-auto-wiring.md) — how `Service` receives the manager.

