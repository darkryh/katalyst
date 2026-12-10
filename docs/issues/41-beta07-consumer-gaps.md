# Issue #41: verification report and beta07 plan

> **Status: fixed in beta07**
>
> The investigation below records the behavior at `master @ 534d104` (`v1.0.0-beta06`).
> Items marked **reproduced** were run against that code. See [Fixed by](#fixed-by) for the
> shipped changes and the two deferred items.

**Issue:** *beta06 consumer upgrade: transaction, Gradle-plugin and testing-API gaps to fix in beta07.*

## Verdict at a glance

| # | Claim | Verdict | Kind | Priority |
|---|---|---|---|---|
| 1.1 | Transaction timeout uses the caller's (virtual) clock | **Reproduced** | Bug | P0 |
| 1.2 | 23xxx can't be retried even when opted in | **Confirmed**, and deliberate (a test enforces it) | API gap | P1 |
| 1.3 | `READ_COMMITTED` cannot be requested | **Reproduced** | Bug (design flaw) | P0 |
| 1.4 | `jdbcDispatcher` sizing hidden | **Confirmed** | Hardening | P2 |
| 2.1 | Plugin drags its own KGP into the build classpath | **Confirmed** | Bug (packaging) | P1 |
| 2.2 | `.aot` / library mode undocumented | **Partly wrong**: both are documented, but in one line, and library mode depends on plugin order | Docs | P2 |
| 2.3 | Test coverage excludes project dependencies | **Confirmed**: by design, but a bad default | Enhancement | P1 |
| 2.4 | Test module can't depend on a linked app module | **Confirmed in code** | Bug | P1 |
| 2.5 | `JavaExec` gets no plan | **Confirmed**: `launches {}` doesn't cover this case | Feature gap | P1 |
| 2.6 | Seal error prints hashes | **Confirmed** | Diagnostics | P2 |
| 2.7 | Plain `java -cp dir:app-all.jar` | JVM flags: really optional (docs only). Prepended dir: **likely broken** (code path) | Bug + docs | P1 |
| 2.8 | Build-time artifacts on a lower JVM | **Deferred.** Feasible with changes to how the linker runs **in the Gradle daemon**. | Enhancement | P3 |
| 3.1 | `katalystTest {}` / `env.runTest {}` | Worth adding | API | P1 |
| 3.2 | `env.concurrently(n)` | Worth adding | API | P2 |
| 3.3 | `@KatalystTest` JUnit 5 extension | **Deferred** | API | P3 |
| 4.1 | `save()` contract in a migration guide | KDoc and `persistence.md` already describe it; the **migration guide** is missing | Docs | P2 |
| 5 | Migration guide, Kotlin range | No migration guide or changelog exists | Docs | P1 |
| 6 | Consumer-surface regression coverage | Valid. The plugin suite has **no multi-module fixture** | Tests | P1 |

---

## 1. `katalyst-transactions`

### 1.1 Timeout measured on the caller's clock: reproduced

`DatabaseTransactionManager.kt:250` arms `withTimeoutOrNull(activeConfig.timeout)` in the caller's
context. The JDBC work then hops to `jdbcDispatcher` at line 372. `withTimeout` takes its `Delay` from
the context it is called in. Under `runTest` that is the virtual-time scheduler, which sees no queued
work while the IO thread is busy, so it jumps the clock 30 s ahead.

Reproduction (H2 via Hikari, `runTest { manager.transaction { Thread.sleep(50); "ok" } }`):

```
TransactionTimeoutException: Transaction timeout after 30s (attempt=0, timeout=30s)
  caused by: TimeoutCancellationException: Timed out after 30s of _virtual_ (kotlinx.coroutines.test) time.
  To use the real time, wrap 'withTimeout' in 'withContext(Dispatchers.Default.limitedParallelism(1))'
```

Production callers on real dispatchers are not affected. The fix is still right on its own terms: the
timeout bounds JDBC work, so it should run on the clock that work runs on.

**Fix.** Arm the timeout inside the JDBC dispatcher, around the whole attempt:

```kotlin
result = withContext(jdbcDispatcher) {
    withTimeoutOrNull(activeConfig.timeout) { ResultBox(executeTransactionBlock(...)) }
} ?: outcomeState.committedResult() ?: throw TransactionTimeoutException(...)
```

`executeTransactionBlock`'s inner `withContext(jdbcDispatcher + …)` then needs no re-dispatch.
Side effect: BEFORE_BEGIN and rollback adapters now run on the JDBC dispatcher, not the caller's.
`CurrentWorkflowContext` is a context element, so it still propagates. Audit the adapters for
thread-locals. The retry backoff `delay` stays in the caller's context, which is correct: under
`runTest` it is skipped virtually.

**Tests.** (a) the reproduction above returns `"ok"`. (b) `timeout = 200.ms`, a block sleeping
1 s, inside `runTest` → `TransactionTimeoutException` after roughly 200 ms of wall time.
(c) Rerun the existing `TransactionTimeoutRetryTests` unchanged.

### 1.2 Unique violations can't be retried: confirmed, deliberate

`shouldRetryException` (`DatabaseTransactionManager.kt:656`) vetoes any cause whose SQLState starts
with `23` **before** it reads `retryableExceptions`.
`DatabaseTransactionManagerRetryClassificationTest` asserts this: *"integrity and cancellation causes
veto explicit retries"*. So this is not an accident. The defect is that an explicit opt-in is
silently ignored, with no warning.

The veto exists for a good reason: it stops a blanket `retryableExceptions = setOf(SQLException::class)`
(the beta05 default) from retrying constraint violations. Letting the **class set** override it would
bring that hazard back. Retrying a check-then-insert block after `23505` is still a legitimate
pattern: the retry is a new transaction with a fresh snapshot, so it sees the winner's row.

**Fix (recommended).** Add a precise predicate, checked after the cancellation veto and before the
integrity veto:

```kotlin
data class RetryPolicy(
    ...,
    /** Explicit opt-in that wins over every default rule except cancellation. */
    val retryIf: ((Throwable) -> Boolean)? = null,
)
```

Order: attempts exhausted → cancellation (always vetoed) → `retryIf` → 23xxx veto → `nonRetryable`
→ `retryable` → confirmed abort / acquisition failure. Also log one WARN the first time a 23xxx
error matches `retryableExceptions` but is vetoed, so the silent case becomes visible.

Note for the consumer: their race is caused by 1.3. With READ_COMMITTED honored, the read after
`pg_advisory_xact_lock` sees the winner's commit and no retry is needed. `INSERT … ON CONFLICT` is
the most robust option.

**Tests.** A unit test on `shouldRetryException` with `retryIf = { it.sqlState == "23505" }`.
Postgres (testcontainers is already a test dependency): two concurrent check-then-insert
transactions → default policy, the loser throws; with `retryIf`, the loser takes the update path.

### 1.3 `READ_COMMITTED` cannot be requested: reproduced

`jdbcIsolationOverride()` (`DatabaseTransactionManager.kt:319`) maps `READ_COMMITTED → null`,
because READ_COMMITTED is also the default value of `TransactionConfig.isolationLevel`. With a
DataSource, Exposed 1.6.1 resolves `null` to `db.dataSourceIsolationLevel`, which is the pool's level
(`TransactionManager.kt:38-50` in exposed-jdbc). Katalyst's pool default is `TRANSACTION_REPEATABLE_READ`.

Reproduction (Hikari pool at REPEATABLE_READ, `TransactionConfig(isolationLevel = READ_COMMITTED)`):
the connection inside the transaction reports isolation `4` (REPEATABLE_READ), not `2`.

The KDoc documents this as intentional, but the API offers no way to say "READ COMMITTED, really".

**Fix (recommended).** `val isolationLevel: TransactionIsolationLevel? = null`, where `null` means
"inherit the pool". Every enum value then becomes an explicit override, and `jdbcIsolationOverride`
becomes a total mapping. I prefer this to adding a `POOL_DEFAULT` constant: that would not be an
isolation level, and it would break exhaustive `when`s just the same.

- ABI: the JVM descriptor is unchanged (nullability is metadata only), so `apiDump` will show a
  metadata-only diff. Source: callers doing `config.isolationLevel.name` must add `?.`. Acceptable
  in a beta.
- Behaviour change for release notes: code that explicitly wrote `READ_COMMITTED` gets READ
  COMMITTED from now on, as it asked. Code that never set it is unchanged.
- Update `warnIfIsolationCannotBeApplied`, the KDoc, `docs/reference/transactions.md`, and the
  existing isolation test that pins the old mapping (`DatabaseTransactionManagerIsolationLevelTest`,
  around line 151).

**Tests.** H2 pool at REPEATABLE_READ: explicit `READ_COMMITTED` → `2`, no config → `4`. Postgres:
`SHOW transaction_isolation` → `read committed` / `repeatable read`.

### 1.4 `jdbcDispatcher` sizing: confirmed

All three construction sites (`DIConfiguration.kt:304`, `:353`, `CoreDIModule.kt:54`) use the
primary constructor, so the dispatcher is always the shared `Dispatchers.IO` (64 threads, contended
by everything else in the app). The capacity rule in the KDoc is invisible to users.

**Fix.** Default to a dedicated view, `Dispatchers.IO.limitedParallelism(max(64, maxPoolSize * 2))`.
`limitedParallelism` on IO is elastic and not bounded by IO's 64. This fixes the default with no
configuration. Add an optional `DatabaseConfig.jdbcParallelism: Int?` (YAML key documented in
`configuration.md`, bound through config-provider as AGENTS.md requires). Log a WARN at boot only
when an explicit value is below `maxPoolSize * 2`. Pass the dispatcher at all three sites, and fold
them into one factory while doing so.

---

## 2. Gradle plugin and AOT

### 2.1 The plugin pulls in KGP 2.5.0: confirmed

`platform/katalyst-gradle-plugin/build.gradle.kts` declares `implementation(libs.kotlin.gradle.plugin)`
and the serialization plugin. Only `KatalystPlugin` (the umbrella) uses KGP. `KatalystAotPlugin` uses
plain Gradle APIs. Both plugin ids ship in **one jar**, so applying `.aot` still lifts the build's KGP.
The plugin's other runtime dependencies (`katalyst-aot` → ASM, kotlin-metadata-jvm,
kotlinx-serialization-json) also land on the buildscript classpath. ASM in particular is shared with
Shadow.

**Fix (recommended): split the artifact.**

- New `katalyst-aot-gradle-plugin` holds `KatalystAotPlugin`, the extension, the tasks and packaging.
  No KGP and no serialization plugin.
- `katalyst-gradle-plugin` keeps the umbrella and depends on the new artifact plus KGP. This keeps
  the zero-config promise of `consumer-smoke` (apply only `id("io.github.darkryh.katalyst")`).
- The `.aot` marker points to the new artifact. Consumers using `plugins { id(...) }` notice
  nothing. Build-logic consumers that depend on the jar coordinate switch artifacts (release note).

The alternative, `compileOnly` KGP in one artifact, breaks single-module apps that never declare a
Kotlin plugin. Document the supported KGP range either way.

### 2.2 Library-module entry point: partly wrong

At the `v1.0.0-beta06` tag, `docs/reference/gradle-plugin.md` documents both `.aot` ("applies only
the linking") and library mode ("`java-library` applied before `io.github.darkryh.katalyst`"). The
real problems:

- `.aot` gets one sentence and no example for a convention plugin.
- Library mode depends on plugin order: `KatalystPlugin.kt:28` checks `hasPlugin("java-library")` at
  apply time. If a convention plugin applies katalyst first, `application` is wired.
- The umbrella also forces `jvmToolchain(25)` (line 34).

A `katalyst { mode = LIBRARY }` switch **cannot work**: `application` is applied before the extension
can be configured.

**Fix.** Docs: a "multi-module builds" section with a build-logic example applying `.aot`, an
explanation of the order rule, and when to pick which id. Optional: a third id,
`io.github.darkryh.katalyst.library` (Kotlin JVM, serialization, `java-library`, linking), which
removes the order trap.

### 2.3 Test plans cover only the module's own packages: confirmed, by design

`TestCoverage.packages(classes)` (`KatalystAotTask.kt`) uses only the project's own classes
directories. `LoadedPlan.kt:154` then rejects any `scan()` outside that coverage. This is documented
("Test coverage"), but in a modular backend the normal case is a module's tests booting components
from its project dependencies.

**Fix.**

- Default coverage = own packages ∪ packages of **project** dependencies on that test task's runtime
  classpath. Identify them via `incoming.artifacts` whose `componentIdentifier is
  ProjectComponentIdentifier`, and compute their packages from jars or class directories.
  `testScanPackages` still replaces the default.
- The error names the fix: *"…outside test plan coverage [app.chat]. Add them in project ':chat':
  `katalyst { testScanPackages.addAll("app.user", …) }`, or depend on the module that contains them."*
  Coverage comes from the plan, so carry the Gradle project path in the plan metadata.
- Risk: a wider UNION link can fail on a dependency package that was deliberately unlinkable. The
  error must name the package, and the override is the escape hatch.

### 2.4 A test module can't depend on a linked application module: confirmed in code

`main.output.dir(builtBy = link, plan)` (`KatalystAotPlugin.kt:112`) puts the plan in the app's main
output, and so in its jar. On a consumer's test classpath, `ClassFiles.kt:95` rejects the reserved
entry. Classes-dir substitution then fails the seal, as the issue shows. Even if the linker accepted
the jar, `rejectCompetingProductionPlans` would reject two plans at runtime.

**Fix (as the issue proposes, variant-aware).**

- Producer (application mode): register a consumable `unlinkedRuntimeElements` with
  `katalyst.linkage = unlinked`, built by a `katalystUnlinkedJar` task (classes + resources, no plan,
  no qualification). Mark `runtimeElements` as `katalyst.linkage = linked`.
- Consumer (`.aot` plugin, every `Test` task's runtime classpath configuration, and opted-in
  `JavaExec` from 2.5): request `katalyst.linkage = unlinked`. Ordinary libraries carry no attribute
  and stay compatible. Add a compatibility rule linked → unlinked, plus a disambiguation rule that
  prefers unlinked, so a producer built with an older plugin still resolves.
- The test plan then links against the unlinked jar, so the seal matches by construction.

**Acceptance.** Fixture `:app` + `:e2e` with `testImplementation(project(":app"))`,
`scan("<app root>")`: links and boots with zero configuration.

### 2.5 `JavaExec` launchers get no plan: confirmed gap

`launches {}` exists and is documented, but it is wired only inside `withPlugin("application")`
(`KatalystAotPlugin.kt:44`, `:174`), and it links `main.runtimeClasspath`. A dev seeder on the
**test** classpath calling `katalystTestEnvironment`, or any library-mode module, can't use it.

**Fix.** Generalise the per-`Test` wiring (`registerTestPlan` / `attachTestPlan`) into a function
over "a task with a classpath", and expose it:

```kotlin
katalyst { link(tasks.named<JavaExec>("seed")) }   // UNION test-style plan from that task's classpath
```

Tasks must be registered at evaluation time, the same rule as `Test` tasks. Document both mechanisms
side by side: `launches` = a second production entry point; `link` = a tool or seeder launch.

### 2.6 The seal error is unreadable: confirmed

`ClasspathSeal.verify` (`ClasspathSeal.kt:76-84`) prints only signatures. A directory signature is a
bare content hash. At runtime the actual `File` for every signature is known (`effective`).

**Fix.** Print the actual path at the mismatch, plus a window of about 3 entries on each side,
expected vs. actual. Mark appended or removed entries. For the expected side, keep a parallel
`dependencyLabels` list in the plan (jar name or project-relative directory). It is diagnostic only
and excluded from `matches`.

### 2.7 Plain `java -cp <config-dir>:app-all.jar`: likely broken

- **JVM flags.** Only `run` and the start scripts add `-XX:+UseCompactObjectHeaders` /
  `--enable-native-access`. Nothing at boot requires them. This needs docs only.
- **Prepended directory.** The fat-archive fast path is
  `launch.singleOrNull()?.takeIf { it.isFile && … }` (`LoadedPlan.kt:178`), which means exactly one
  classpath entry. With a config directory in front, the launch takes the full
  `ClasspathSeal.verify`, built for the linked layout, so a fat jar plus a directory should fail with
  `runtime classpath differs…`. The plugin suite has no test for this. **Prove it with a fixture
  before fixing.**

**Fix.** A fat launch may carry extra entries that are directories with **no `.class` files and no
`META-INF/katalyst/`**: resource and config overlays, which may shadow `application.yaml` as
intended. Code-bearing extras are still rejected, because they could shadow linked classes. Apply
the same rule in the thin-layout check if the fixture shows it fails there too.

### 2.8 Build-time artifacts on a lower JVM (deferred)

`KatalystAotTask.link()` calls `KatalystAotCompiler.generate(...)` **in-process**. `useToolchain`
only reads the toolchain's metadata and its `lib/modules` image. So the daemon really does run the
linker, and lowering the bytecode target means retargeting the plugin, `katalyst-aot`,
`katalyst-aot-spi`, `katalyst-discovery-model` and the companions.

The better long-term design is the Worker API with `processIsolation` on the app's toolchain. Only
the thin plugin classes would need a lower target (17), and it would also remove the ASM and
kotlin-metadata pollution from 2.1. This is real work for a nice-to-have. Schedule it after beta07.

---

## 3. Testing API

`katalyst-testing-core` depends on `kotlinx-coroutines-core` only, not `-test`.

### 3.1 Real-time entry points (recommended)

```kotlin
fun katalystTest(
    configure: KatalystTestEnvironmentBuilder.() -> Unit,
    timeout: Duration = 60.seconds,
    block: suspend KatalystTestEnvironment.() -> Unit,
)                                    // build → run → close (also on failure)

fun KatalystTestEnvironment.runTest(timeout: Duration = 60.seconds, block: suspend KatalystTestEnvironment.() -> Unit)
```

Implement both with `runBlocking(Dispatchers.Default) { withTimeout(timeout) { … } }`. That gives
real time, no new public dependency on `kotlinx-coroutines-test` (whose `TestResult` would leak into
the signature), and a `Unit` return that JUnit accepts. Call it something other than `runTest` if a
clash with the `kotlinx.coroutines.test.runTest` import proves confusing in practice; `env.test { }`
is a fallback name. After 1.1 lands this is ergonomics, not a workaround. It is still worth it.

### 3.2 `concurrently` (recommended)

```kotlin
suspend fun <T> KatalystTestEnvironment.concurrently(times: Int, block: suspend (index: Int) -> T): List<Result<T>>
```

Use a dedicated fixed pool of `times` threads (blocking JDBC needs real threads to race) and a
`CountDownLatch` or `CompletableDeferred` start gate. Return one `Result` per index, in order.

### 3.3 `@KatalystTest` JUnit 5 extension (deferred)

Useful, but it adds a JUnit Jupiter API dependency and lifecycle policy (per-class vs. per-method,
`env` injection). Do it after 3.1. 3.1 already removes most of the `lateinit` boilerplate, and the
`lateinit` teardown error disappears with `katalystTest`.

---

## 4–5. Docs and release hygiene

- `save()`: the KDoc (`CrudRepository.kt:100-131`) and `docs/reference/persistence.md` ("What `save()`
  does with a non-null id") already describe the generated vs. assigned id rule. Only the migration
  entry is missing.
- Add **`docs/how-to/migrate-beta05-to-beta06.md`** (or `docs/reference/migration.md`, with one
  section per beta). It covers: Java 25; mandatory build-time linking; `katalyst-scanner` /
  `katalyst-analysis` removed; the retry default narrowed + the 23xxx veto (1.2); the JDBC dispatcher
  (1.1); `save()` (4.1); `.aot` for library modules (2.2). Add a beta06 → beta07 section for the
  changes in this plan (`isolationLevel` nullable, `retryIf`, plugin artifact split).
- **Kotlin range.** Libraries are built with Kotlin 2.5.0 and no `apiVersion` / `languageVersion`
  pin. Consumers on 2.4.x work through the compiler's N+1 metadata compatibility; 2.3 and older do
  not. Either state "Kotlin ≥ 2.4" or pin `apiVersion = languageVersion = 2.4` in
  `BaseConventionPlugin` to make that window a guarantee. Recommended: pin and state it.

---

## 6. Regression coverage

**Plugin (TestKit, `platform/katalyst-gradle-plugin`).** The suite has no multi-module fixture.
Extend `Fixture.kt` to support `settings.gradle.kts` with several projects, then add:

- module tests booting a dependency module's components (2.3)
- `:e2e` depending on a linked `:app` (2.4)
- `JavaExec` seeder via `katalyst { link(...) }` (2.5)
- a fat jar via `java -cp <dir>:app-all.jar` with no extra flags (2.7)
- a seal mismatch message naming paths (2.6)
- applying `.aot` does not change the build's KGP version (2.1)

**Transactions.** The tests listed in 1.1–1.3. The Postgres ones use the existing testcontainers
dependency.

**Consumer surface.** After publishing to Maven Local, run
[`consumer-multimodule`](https://github.com/darkryh/katalyst/tree/master/harness/consumer-multimodule) alongside
[`consumer-smoke`](https://github.com/darkryh/katalyst/tree/master/harness/consumer-smoke). The multi-module build compiles and
boots against the published AOT plugin and starters, with assertions for the scenarios listed
in its README.

---

## Implementation plan

Ordered by risk. Each phase is a focused commit series per AGENTS.md
(`transactions: …`, `gradle-plugin: …`, `testing: …`, `docs: …`). A regression test is committed
failing-first for every bug.

| Phase | Items | Modules | Notes |
|---|---|---|---|
| A: transactions | 1.1, 1.3, 1.2, 1.4 | `katalyst-transactions`, `katalyst-persistence`, `katalyst-di` | Smallest blast radius, highest value. `apiDump` for `retryIf`, `jdbcParallelism`, nullable `isolationLevel`. |
| B: testing API | 3.1, 3.2 | `katalyst-testing-core` | Depends on A only for its tests. |
| C: plugin packaging | 2.1, 2.2 (docs + optional `.library`) | `platform/katalyst-gradle-plugin`, new `katalyst-aot-gradle-plugin`, BOM | Run `consumer-smoke` and `consumer-multimodule` after `publishToMavenLocal`. |
| D: multi-module linking | fixture first, then 2.3, 2.4, 2.5 | plugin, `katalyst-aot`, `katalyst-di` (`LoadedPlan` message) | The largest piece. Variant design (2.4) gets a short review before coding. |
| E: packaging and diagnostics | 2.7 (prove, then fix), 2.6 | `katalyst-discovery-model`, `katalyst-di`, plugin | |
| F: docs and release | §4–5 migration guide, Kotlin range, release notes | `docs/` | Written last, so it describes what shipped. |
| Later | 2.8 (worker isolation), 3.3 | | Not beta07. |

## Decisions for you

1. **1.3 shape:** nullable `isolationLevel` (recommended) vs. a `POOL_DEFAULT` constant.
2. **1.2 shape:** a new `retryIf` predicate (recommended, keeps the safety veto) vs. letting
   `retryableExceptions` override the 23xxx veto (the issue's simpler variant, which brings back the
   beta05 hazard).
3. **2.1 shape:** split artifacts (recommended) vs. `compileOnly` KGP (breaks zero-config apps).
4. **2.2:** docs only, or also ship an `io.github.darkryh.katalyst.library` id.
5. **Kotlin window:** pin `apiVersion = 2.4`, or just document "≥ 2.4".

## Fixed by

| Item | Commit subject or accompanying change |
|---|---|
| 1.1 wall-clock timeouts, 1.2 precise retry, 1.3 explicit isolation, 1.4 dispatcher sizing | `e47ba7b` — transactions: wall-clock timeouts, explicit isolation, retryIf, sized JDBC dispatcher |
| 2.1 plugin artifact split, 2.2 library plugin, 2.6 seal diagnostics, 2.7 resource overlays | `e085c1a` — gradle-plugin: split the AOT plugin artifact, add a library id, accept resource overlays on fat jars |
| 2.3 project dependency coverage, 2.4 tests depending on applications, 2.5 JavaExec linking | `c0937da` — gradle-plugin: link multi-module test suites, application dependencies and JavaExec tools |
| 2.8 lower Gradle daemon JVM | **Deferred.** The linker still runs in-process. |
| 3.1 real-time test helpers, 3.2 concurrent calls | `65c9354` — testing: add katalystTest, env.runTest and env.concurrently |
| 3.3 JUnit 5 extension | **Deferred.** Use `katalystTest` for per-test setup and teardown. |
| 4.1 `save()` migration entry, 5 beta05 through beta07 migration | [Migration guide](../how-to/migrate-to-beta07.md) in this documentation update. |
| 5 Kotlin compatibility | `bebb43c` — build: pin published modules to Kotlin 2.4 API and language level |
| 6 regression tests | The transaction, testing, and Gradle plugin commits above add focused regression coverage. This update adds a TestKit case that resolves the linked application JAR from a plain Kotlin JVM consumer. |
