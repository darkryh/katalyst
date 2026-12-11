# Migrate to Katalyst beta07

If you are upgrading directly from beta05, follow both sections. Update the Katalyst Gradle
plugin and BOM versions together.

## beta05 → beta06

| Change | Who is affected | What to do |
|---|---|---|
| **Java 25 is required.** The framework targets JVM 25. | Builds, CI, and deployments using Java 21–24. | Run Gradle on JDK 25, use the Java 25 toolchain, and upgrade the JVM in the deployment environment. |
| **Build-time linking is mandatory.** Production and test boot require a matching plan. Runtime scanning and its fallback were removed. | Applications that booted from a plain classpath, IDE launcher, or custom packaging task. | Apply the Katalyst Gradle plugin, rebuild, and launch with Gradle `run` or a linked distribution. Keep `scanPackages(...)` aligned with the linked roots. See [Gradle plugin](../reference/gradle-plugin.md). |
| **`katalyst-scanner` and `katalyst-analysis` were removed.** | Builds that depended on those artifacts or used their discovery APIs. | Remove the dependencies and imports. Use the linked plan and the `katalyst-graph.json` report for wiring diagnostics. |
| **The default retry policy is narrower.** Beta05 defaulted `retryableExceptions` to `setOf(SQLException::class)`. Beta06 retries only confirmed aborts (`40001`, `40P01`) and transient connection acquisition failures by default. SQLState class `23` is vetoed even when an exception class matches `retryableExceptions`. | Transactions that relied on blanket SQL retries. | Review failure handling and opt in only to failures that are safe to replay. For a specific integrity violation, use the beta07 predicate below. |
| **Root transactions run on the JDBC dispatcher.** Beta05 ran them in the caller's dispatcher. Beta06 defaults to `Dispatchers.IO`. | Callers relying on a specific thread or running concurrent transactions with a custom dispatcher. | Propagate thread-affine state through the coroutine context. If you supply a JDBC dispatcher, size it so connection waiters leave capacity for active transactions to resume. |
| **`CrudRepository.save()` retains its ID contract.** Both releases insert a null ID and update a non-null ID. If the update affects zero rows, an assigned ID falls back to insert and a generated ID raises `StaleEntityException`. | Repository callers and table mappings. | Use `id = null` to create a generated-ID entity, map caller-owned keys with `assignedId(...)`, and handle stale updates. See [Persistence](../reference/persistence.md#what-save-does-with-a-non-null-id). |
| **Library modules can link test plans.** `io.github.darkryh.katalyst.aot` adds linking to an existing JVM build and adds a production plan when `application` is present. | Multi-module builds and convention plugins. | Apply `.aot` for libraries whose JVM plugins are already configured. In beta06, if you use the umbrella plugin for a library, apply `java-library` first to get library mode. |

## beta06 → beta07

| Change | Who is affected | What to do |
|---|---|---|
| **`TransactionConfig.isolationLevel` is nullable.** `null` inherits the connection's isolation. Explicit `READ_COMMITTED` now overrides it. | Callers that set `READ_COMMITTED` or read `isolationLevel` as a non-null value. | Omit the setting or pass `null` to inherit. Keep an explicit `READ_COMMITTED` to request that level, and handle null when reading the property. |
| **`RetryPolicy.retryIf` can opt specific failures into retry.** It runs ahead of the default integrity-violation veto. Cancellation, the attempt limit, and commit safety still apply. | Workflows that can safely replay after a specific integrity violation. | Match the SQLState in the cause chain and put the entire check-then-insert in the transaction. See the example below. |
| **Transaction timeouts use wall-clock time.** The deadline is armed on the JDBC dispatcher, including when the caller uses `kotlinx.coroutines.test.runTest`. | Coroutine test suites using virtual time. | Keep existing `runTest` suites. Use real elapsed time when testing JDBC deadlines. |
| **The default JDBC dispatcher scales with the pool.** Katalyst uses an IO dispatcher view sized to `max(64, 2 × maxPoolSize)` per boot. | Applications using Katalyst-managed transactions. | Leave the default in place or set `database.jdbcParallelism` to a positive override. See [Configuration](../reference/configuration.md). |
| **Real-time integration-test helpers are available.** | Suites using hand-written coroutine wrappers or race harnesses. | Use `katalystTest` to scope the environment to one test, `env.runTest` for an environment you own, and `env.concurrently` for simultaneous calls. See [Testing](../reference/testing.md). |
| **Kotlin warns on uses of `@KatalystInternalApi` without opt-in.** | Callers of framework internals that may change without notice. | Use documented APIs where available, including `SqlExecutor`, `env.database`, or the public `DatabaseFactory` operations. Scope any necessary `@OptIn(KatalystInternalApi::class)` to the declaration that uses the internal API. See [Persistence](../reference/persistence.md#databasefactory). |
| **The AOT plugin has its own artifact.** The existing plugin IDs and marker coordinates stay the same. The standalone AOT artifact has no Kotlin Gradle plugin dependency. | Build logic or convention plugins that depend on the implementation artifact to apply `.aot`. | Switch that dependency to `io.github.darkryh.katalyst:katalyst-aot-gradle-plugin`. For `plugins { id(...) }` declarations, update the version. |
| **`io.github.darkryh.katalyst.library` wires library mode directly.** It applies Kotlin JVM, serialization, `java-library`, and linking. | Library modules using the umbrella plugin and relying on plugin order. | Use `.library` for the standard Katalyst library setup or keep `.aot` with your own JVM conventions. |
| **Test-plan coverage includes project dependencies.** The default covers the module's own packages and those in Gradle project dependencies on the suite's runtime classpath. | Multi-module test suites. | Use the default for project dependency packages. Keep `testScanPackages` when you need explicit coverage, since it replaces the default. |
| **Tests can depend on an application module.** The AOT plugin selects the application's unlinked JAR for the test runtime. | Separate integration or end-to-end test modules. | Apply the AOT plugin (directly or through another Katalyst plugin) and declare `testImplementation(project(":app"))`. With default coverage, `scan(...)` can select the app's packages without extra linkage configuration. |
| **`katalyst { link(...) }` links custom `JavaExec` tasks.** | Tools or seeders that boot a test environment in an app or library module. | Register the task during build script evaluation and call `katalyst { link(tasks.named<JavaExec>("seed")) }`. Use the task's intended runtime classpath. See [Gradle plugin](../reference/gradle-plugin.md#several-launches). |
| **Qualified fat JARs accept resource-only directories.** | Direct Java launches with external configuration. | On Unix, use `java -cp config:app-all.jar com.example.MainKt` to load external resources first. Overlay directories must be free of `.class` files and `META-INF/katalyst/` entries. |
| **Published JVM libraries support Kotlin 2.4+.** Their language and API levels are pinned to 2.4. | Kotlin projects consuming Katalyst libraries. | Use Kotlin 2.4 or newer. If the build selects its own Kotlin Gradle plugin, use the standalone `.aot` plugin for linking. |
| **New boot plans use format version 7.** | Applications and suites upgrading from beta06, including packaged deployments. | Rebuild with beta07 to relink the plans against the upgraded classpath, then redeploy the rebuilt artifacts. |

In a service with a check-then-insert that can race on a unique key, opt in to PostgreSQL
SQLState `23505`. A retry starts a fresh transaction and runs the lookup again.

```kotlin
import java.sql.SQLException

val retryUniqueRace = RetryPolicy(retryIf = { failure ->
    generateSequence(failure) { it.cause }
        .any { it is SQLException && it.sqlState == "23505" }
})

suspend fun findOrCreate(email: String) = transaction(
    config = TransactionConfig(retryPolicy = retryUniqueRace),
) {
    accounts.findByEmail(email) ?: accounts.save(Account(id = null, email = email))
}
```
