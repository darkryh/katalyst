# Experiments after the baseline

These are proposals from reading the code. Measure each change separately against the same workload and
drop gains below 3%. Preserve the JVM API and defaults. References use the unique Kotlin file names in
this checkout. Tests marked **add** are missing coverage to write before a change.

## 2. Pool size and JDBC parallelism

- `DatabaseConfigurationBuilder.kt:81–92,122–123`, `DatabaseFactory.kt:96–97`. First sweep total pool
  budgets 5, 10 and 20 at a fixed instance count (at most five), then vary minimum idle independently.
  Use the existing YAML overrides. Check the sum of open connections and pending checkouts. Reducing
  the minimum can shift connection latency into the first burst. Protect with
  `DatabaseFactoryTest`, `KatalystApplicationBuilderTest` and **add** a burst after idle with a checked-out
  connection. The dedicated migration connection is outside Hikari's limit.
- `JdbcTransactions.kt:11–22`, `DatabaseTransactionManager.kt:255–260,386–393`. Compare the existing
  dispatcher with explicit `jdbcParallelism = 2 * maxPoolSize` and `4 * maxPoolSize` per instance.
  The floor of 64 limits concurrent tasks. It does not preallocate 64 threads. A checkout can block
  the worker needed to resume a transaction holding the last connection. Keep `JdbcTransactionsTest`
  and `TransactionTimeoutRetryTests`. **Add** a suspended holder, concurrent waiters and a bounded
  completion check on a one-connection pool.

## 3. Transaction work

- `TransactionContext.kt:46–49,104–124`, `TransactionAdapterRegistry.kt:93–177`,
  `DatabaseTransactionManager.kt:294,373,416,436,447,481,497`. Allocate queues and drain lists on first
  use under their existing synchronization. Separately, give manager calls an internal path through
  the same adapter loop that omits timing and result objects when no report or debug output is needed.
  Every adapter must still run in order, including those that publish the first event. Preserve
  fail-fast, cancellation, savepoints and final drains. Use `TransactionEventContextTest`,
  `TransactionAdapterRegistryTest`, `TransactionAdapterRegistryPhaseLoggingTest` and
  `NestedEventsDatabaseTest`. **Add** result-free and reporting path parity for failures.
- `DatabaseTransactionManager.kt:235–250,304,621–643`. Measure UUID generation separately. If costly,
  try a thread-local cryptographic random source for UUIDv4 bytes, keeping distinct workflow and
  attempt IDs. Preserve inherited workflow IDs, retry boundaries and cleanup. For contention, compare
  the per-manager map with an atomic 128-slot registry, claiming and releasing by slot identity.
  Preserve the bound and snapshot order. Use `CurrentWorkflowContextTest`,
  `DatabaseTransactionManagerJoinBehaviorTest` and **add** concurrent snapshots during retries,
  cancellation and more than 128 attempts. Do not replace the IDs with predictable counters.
- `TransactionTelemetry.kt:36–45,63–69`. First sort the copied durations outside the lock. If recording
  still contends, test a sequenced ring with safe publication. Keep the most recent 256 samples, exact
  outcome counts and percentile rounding. Use `TransactionTelemetryTest` and **add** wraparound and
  concurrent snapshot tests. The existing tests cover counters only.

## 4. PostgreSQL startup and updates

- `PendingDatabaseFactory.kt:24–56`, `DatabaseFactory.kt:52–53`, `MigrationLock.kt:47–58`.
  If the second authentication dominates, open the dedicated PostgreSQL session during registration
  once migrations are known to be enabled. Take the advisory lock only at the existing boundary.
  Never recycle a locked session through the pool. Close a late or unused session on every failure.
  Protect with `PendingDatabaseFactoryTest`, `ConcurrentMigrationBootTest`, `MigrationAtomicityTest` and
  **add** abandoned-session, unlock-failure and pool-size-one tests on PostgreSQL. Trust is only a
  diagnostic control.
- `CrudRepository.kt:119–130,306–317`. Benchmark a separate update fixture first. The baseline write
  inserts into a different table and cannot measure this change. Try PostgreSQL `UPDATE … RETURNING`
  with the existing mapping, retaining other dialects' reload path. Preserve caller-assigned fallback,
  stale generated IDs, mapped and generated values, telemetry and custom `findById` semantics.
  A trigger that changes the row again after the update can make the returned row differ from a reload.
  Retain the reload wherever equivalence is unproven. Use `CrudRepositoryTest` and **add** PostgreSQL
  trigger, generated-column, overridden lookup and statement-count cases.
