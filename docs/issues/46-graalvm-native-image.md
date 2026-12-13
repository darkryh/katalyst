# Issue #46, item 2: GraalVM native image plan

> **Status: experimental, in progress on `exp/graalvm-native`.** Not merged and not released.
> Progress is tracked in [Progress](#progress).

Katalyst applications should compile to native binaries with **no change to application code**. This
file records what was decided, why, what was measured, and what each step must prove. It was agreed
between Claude (architecture and review) and Codex `gpt-6.3-astra` over two debate rounds on
2026-12-11, using a working spike.

## Decision

**Yes, as an optional target.** An application adds the official GraalVM Gradle plugin and runs
`nativeCompile`. Katalyst configures the rest from the boot plan it already builds.

```kotlin
plugins {
    id("io.github.darkryh.katalyst") version "..."
    id("org.graalvm.buildtools.native") version "..."   // optional
}
```

Fixed requirements:

1. Same user API and same automatic binding. No new annotations, no source edits, same `main`.
2. The best-performing option that meets requirement 1.
3. JVM users are unaffected unless they opt in.

The first supported combination is **CIO + PostgreSQL**. CIO has no HTTPS, so TLS needs a proxy.

## How the work is organised

| | Scope | Done when |
|---|---|---|
| **Round 1: full implementation** | Milestones 1 to 4 below | Every feature listed in milestone 3 works in a real binary without agent files, and the JVM suite still passes |
| **Round 2: optimization** | Milestone 5 | Measured against the gates, on Linux as well as macOS |

One agent implements and validates: Codex `gpt-6.3-astra` for milestone 1, then a single Claude Opus sub-agent
for milestones 2 and 3, then Codex `gpt-6.3-astra` again from milestone 4. Claude owns the architecture, reviews each milestone, re-runs the checks independently and commits.
Correctness comes first: Round 1 does not trade it for speed, and speed ideas go to the Round 2 list.

## What the spike proved

Scratch copy of beta09, Oracle GraalVM 25.0.4, macOS arm64. CIO, Koin, Exposed, HikariCP, Logback, JSON.

- The unmodified app compiled, read its YAML, then stopped in `GenerationManifest.origin` with
  `unsupported plan URL protocol resource`. **That was the only hard stop.**
- With a 7-line native branch in `LoadedPlan.load` (read the plan resource; skip the seal, the manifest
  and class prefetch) plus tracing-agent metadata, everything tried worked on PostgreSQL: private and
  internal services, default arguments, `@ConfigPrefix` with an enum, a `SqlMigration`, an event
  handler, a scheduler job in a `private class`, foreign keys, optional references,
  `enumerationByName`, column defaults, and schema creation.

Application with 500 extra services, time to the first database-backed response:

| | JVM 25 | JVM + trained AOT cache | Native |
|---|---|---|---|
| First database response | ~650 ms | ~306 ms | **~95 ms** |
| Idle memory (RSS) | 202 MB | 182 MB | **68 MB** |
| Memory after load | ~350-410 MB | ~430-535 MB | **~65-85 MB** |
| Database route, warm | ~8,450 req/s | ~8,640 req/s | ~8,230 req/s |
| Trivial route, warm | **~110,000 req/s** | ~111,000 req/s | ~97,000 req/s |

One native build took about 75 s and up to 6.4 GB of RAM, and produced a 91 MB file. Profile-guided
optimization (PGO) gave a 66 MB file but did not clearly close the throughput gap.

**Limits of these numbers:** one Mac, a generated application, agent-recorded metadata, and no JVM heap
limit. Trust the direction, not the exact figures.

Component discovery and registration took about 4 ms of boot in the smaller application. Direct calls are
therefore justified by **correctness** (the compiler verifies reachability, metadata cannot drift, the JVM
uses the same path), not by speed. The speed comes from native itself.

## Design

| Topic | Decision |
|---|---|
| Container | Keep Koin. It only stores instances that are already built. |
| Plan | One plan format for JVM and native, decoded at run time. |
| Type and member access | One generated **registry** with class literals and direct calls, found through a constant-name `Class.forName`, which native-image resolves at build time. |
| Non-public members | Extend the existing **same-package helpers** to scheduler methods, tables, properties and routes. A Kotlin file-level `private class` is package-private in bytecode, so a helper in its package reaches it. |
| Truly private members | Exact generated metadata for that member only. |
| Seal (JAR verification) | Verified **when the image is built**. The JVM keeps its runtime checks unchanged. |
| Serializers | Scan the whole linked runtime classpath for `@Serializable` and generate exact metadata. |
| Third-party libraries | GraalVM's reachability metadata repository through the official plugin. Katalyst ships only the gaps, such as Exposed column types in `katalyst-persistence`. |
| Gradle | Contribute only when `org.graalvm.buildtools.native` is applied. That plugin owns toolchains, compilation, PGO and the agent. |
| Tracing agent | An audit for development and CI. Never the source of truth, because it misses code that was not exercised. |

### Rejected

| Option | Why |
|---|---|
| A custom reflection library | Duplicates the linker, and still cannot reach private members or handle Kotlin defaults without it |
| Replacing Koin | No measured cost to recover |
| Rewriting bytecode of user classes | Package helpers cover almost everything; metadata covers the rest |
| A generated launcher replacing `main` | Constant-name lookup works with `mainClass` unchanged |
| `ServiceLoader` for the registry | Adds provider ordering and duplicate-provider problems |
| KSP or a compiler plugin | No faster, and more to maintain |

### Members that still need metadata

- Private constructors without default arguments and without a synthetic accessor.
- Private top-level routes without default arguments.
- Private injectable properties or private setters. Ancestor-private properties are already excluded.
- Tables with a private constructor, or an inaccessible singleton or companion field.
- Private value-class `constructor-impl` without default arguments.

A private constructor or function **with** default arguments needs none. The Kotlin compiler gives it a default
bridge that is package-private in bytecode, so the package helper calls it.

Private scheduler methods are already rejected by the linker, so they need nothing.

### What changes inside

```kotlin
// Scheduler jobs. Today: the method is found by its name, as text.
SchedulerCallAccess.invokeMember(service, "com.example.HiddenService", "hiddenJobs", "()L...;", ...)
// After: a direct call from a generated helper in the same package.
(service as HiddenService).hiddenJobs()

// Types. Today, then after.
Class.forName("com.example.WidgetService")
WidgetService::class.java

// Tables. Today, then after.
getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
WidgetsTable
```

| | Part | Reason |
|---|---|---|
| Remove | `CallableInvoker`, `ParameterResolver` | Not used in production. Tests use them as a comparison oracle, so they move to test sources. |
| Remove | `DependencyRequestParser`, `KatalystModuleParametersInjector` | No known use. Confirm first. |
| Remove | `SchedulerCallAccess` | Replaced by direct calls, unless a proven case still needs it |
| Shrink | `ExactJvmInvocation`, `LinkedMembers`, table creation | Kept only for truly private members |
| Replace | Reflection for readiness settings and optional features | Generated code |
| Stay | Koin, the plan, config binders, events, migrations, the user API | Already work natively |
| Stay | JAR verification and class preloading | Still useful on the JVM |

Removing public classes is a small breaking change. It needs a changelog line and an API dump.

## Round 1 milestones

Every milestone starts with a test that fails first, and ends with the full JVM suite passing.

### Milestone 1: native boot and generated metadata

- An unmodified production CIO application boots as a binary, with no JARs or classpath present.
- A tampered or mismatched build input fails the **build**. A binary whose plan was not verified at build
  time refuses to start with a clear message.
- The Gradle plugin generates all Katalyst and application metadata. No agent-generated files.
- `harness/native-smoke` reproduces the spike application: every feature listed in
  [What the spike proved](#what-the-spike-proved), on PostgreSQL and H2, compared with the same
  application on the JVM.

### Milestone 2: registry and direct calls

- The registry and package helpers replace by-name lookups, and the JVM uses them too.
- Existing private, default-argument, value-class and suspend fixtures pass on both targets.
- An application with 500 services needs **zero** per-service reflective type registrations.
- Dead code listed above is removed.

### Milestone 3: real application coverage

The harness exercises the following features, listed in the original risk order.

1. JSON: generics, sealed and polymorphic types, named companions, objects, enums, contextual serializers,
   over HTTP **and** WebSocket.
2. JWT with typed claims, and remote JWKS.
3. The remaining Exposed column types, custom foreign keys, and DAO entities.
4. Netty, including its Linux native transport and HTTP/2. Jetty is recorded as supported or not.
5. PostgreSQL SCRAM and TLS, and custom types. MySQL and MariaDB are recorded as supported or not.
6. Profiles, external config, `-P:` overrides, Logback XML and appenders, telemetry, the TUI inspector,
   readiness, and shutdown on SIGTERM.

Also: multi-module applications, fat JARs, test plans, and nested before-commit events.

### Milestone 4: CI and documentation

- `.github/workflows/native.yml` checks pull requests that touch linking, native metadata, DI, events, the scheduler, engines,
  persistence, configuration, observability, starter builds, dependency versions or the native checks themselves.
  Other pull requests avoid the cost. Weekly and manual runs cover changes outside the filters.
- Four independent Linux jobs run CIO smoke and full coverage on CIO, Netty and Jetty. Each uses Oracle GraalVM
  25.0.4, an isolated Maven repository, four compiler threads, a 6 GB builder heap and a 45-minute timeout.
  CIO and Netty use strict metadata and exit on missing registrations. Jetty relies on feature checks alone.
- CIO checks HTTP/1.1 because the server has no HTTPS or HTTP/2. It runs the same database tests, including
  PostgreSQL over TLS, as the other engines.
- Jetty also starts under a German host locale. The test checks that the process uses `de-DE`, that the image
  contains no German locale and that a PostgreSQL write and read succeed.
- Both scripts passed on macOS arm64 with these limits, including TLS, 21 native checks each on CIO and Netty
  and 23 on Jetty. The largest builder process peaked at 6.80 GB. The GitHub Linux matrix has not run yet.
- [Build a native image](../how-to/build-native-image.md) covers the experimental target and its limits.
  The changelog links to it under Unreleased.

## Round 2: optimization (milestone 5)

The goal is **density**: more total traffic per server by running more instances in the same memory, accepting
somewhat less traffic per instance. Reviewed with Codex on 2026-12-12: native and the registry stay, but request-time
work matters more than the remaining startup work. Measure first, change one thing at a time, and drop what gains less
than 3%. The order:

1. **Fair benchmark on Linux**, with fixed CPU and memory: default JVM, JVM tuned for low memory (small heap, SerialGC,
   compact object headers, trained AOT cache) and native. Measure total requests per second, p99, errors and memory, one
   against one and as many instances as fit, with the same total number of database connections. Use a database route
   whose cost does not grow with the data (`/smoke` and `/rich` do).
   `harness/native-benchmark` runs CIO and Netty with ten pooled connections across the group.
   Done; see [the baseline](#linux-baseline-2026-12-12).
2. **Connections and threads per host.** The default pool limit is 10. JDBC parallelism defaults to
   `max(64, 2 × pool size)`, a concurrency limit, not a count of prestarted threads.
3. **Lighter transactions.** [Measured below](#step-3-lighter-transactions). Keep the current implementation.
4. **PostgreSQL startup and redundant SQL.** Time each phase: pool, migration lock, migrations, schema check, first
   request. `CrudRepository.save` reloads after each update; try `UPDATE ... RETURNING`.
5. **JSON and HTTP.** Profile raw bytes, serialization, content negotiation, injection and telemetry separately.

Then, for native only: PGO, G1 against Serial GC, `-O3`, `-march`, heap settings, trimming, and decoding the plan at build
time if decoding is measurable. Build-time class initialization only where it is provably safe, never for application
singletons, credentials, pools, clocks or threads.

Rejected: replacing Koin, and a snapshot of the built container in the image. Both are risky for a few milliseconds.

A first rough probe on macOS (small application, two runs, busy machine) gave this memory after load: JVM default 400 to
450 MB, JVM with `-Xmx48m`, SerialGC, compact headers and C1 only about 155 MB, native about 95 MB, native with
`-Xmx64m` about 75 MB. The earlier comparison above had no JVM heap limit, so it overstates the gain.

### Linux baseline, 2026-12-12

`harness/native-benchmark/run.sh full` on a Linux arm64 Docker VM (macOS host, Apple M4). Each group shares 2 CPUs, 768 MiB and
10 PostgreSQL connections. Start is the median of 30 runs with an existing schema. The rest are medians of 3 rounds.

| | Start to first DB response | Idle memory, one instance | Requests/s, one instance | Instances that fit | Their memory under load | Their total requests/s |
|---|---|---|---|---|---|---|
| CIO, default JVM | 623 ms | 108 MiB | 19,503 | 4 | 576 MiB | 11,283 |
| CIO, small JVM + trained cache | 255 ms | 116 MiB | 14,196 | 7 | 656 MiB | 6,755 |
| **CIO, native** | **66 ms** | **69 MiB** | **21,809** | **10 or more** | **207 MiB** | **10,955** |
| Netty, default JVM | 713 ms | 122 MiB | 33,768 | 4 | 589 MiB | 21,019 |
| Netty, small JVM + trained cache | 286 ms | 125 MiB | 22,574 | 7 | 655 MiB | 11,086 |
| **Netty, native** | **72 ms** | **80 MiB** | **32,192** | **10 or more** | **206 MiB** | **19,092** |

- The start, idle memory and throughput gates pass. Start is 74 to 75% faster and idle memory 36 to 40% lower than the
  trained JVM. Netty native serves 5% fewer requests than the default JVM, its fastest fair rival. This benchmark does
  not test the JVM regression gate or a real application.
- Ten is the limit of the test (one connection each), not of native memory.
- **More instances do not add traffic when the CPU is the limit.** Every variant served fewer requests in total as a
  group than alone. Netty native lost 41% from 1 to 10 instances. See the separate step 2 controls below.
- The slow PostgreSQL start seen on macOS does not happen on Linux. Of the 66 ms, SCRAM authentication costs about 10.
- Two single-instance trials (Netty native, CIO default JVM) dropped 30 and 246 of 15,000 arrivals at the fixed rate and
  were measured again. The cause is unknown; both runtimes were affected once. The table contains only the retries.
- Samples taken while a game was running on the host were discarded and repeated: all of the interrupted second round
  and the last groups of the first. This was decided by time, not by result.

### Linux baseline on x86_64, 2026-12-13

The same run on Ubuntu without a VM, i7-7700. Each group shares one physical core (two threads), 768 MiB and 10
connections. PostgreSQL data is on tmpfs, because disk sync hid the differences. Do not compare the numbers with the
other host. The low-memory JVM has a 64 MiB heap, Serial GC, compact headers and C1 only.

| | Start to first DB response | Idle memory, one instance | Requests/s, one instance | Instances that fit | Their memory under load | Their total requests/s |
|---|---|---|---|---|---|---|
| CIO, default JVM | 1,679 ms | 108 MiB | 3,245 | 5 | 649 MiB | 816 |
| CIO, low-memory JVM | 1,071 ms | 70 MiB | 3,057 | 8 | 705 MiB | 1,368 |
| CIO, low-memory JVM + trained cache | 579 ms | 62 MiB | 2,775 | 8 | 639 MiB | 1,318 |
| **CIO, native** | **86 ms** | **14 MiB** | **4,995** | **10 or more** | **125 MiB** | **2,922** |
| Netty, default JVM | 1,892 ms | 122 MiB | 5,893 | 4 | 557 MiB | 1,392 |
| Netty, low-memory JVM | 1,210 ms | 81 MiB | 5,463 | 7 | 669 MiB | 2,286 |
| Netty, low-memory JVM + trained cache | 646 ms | 68 MiB | 5,291 | 8 | 659 MiB | 2,016 |
| **Netty, native** | **99 ms** | **12 MiB** | **7,499** | **10 or more** | **142 MiB** | **5,087** |

- **The throughput columns favor native.** Twelve seconds do not warm up a JVM on this host, least of all several JVMs
  sharing one core. Treat them as the first minute after a deployment. With 60 seconds of warmup, one default Netty JVM
  matched one native instance on the database routes (step 3). Groups of fully warm JVMs were not measured.
- `-Xmx64m` on the native image changed neither memory nor throughput beyond the spread. Limit the container instead.
- One k6 window ended one arrival short without dropping any. That sample was first rejected, then accepted when the
  rule was corrected for all samples. One sample with a slow CPU canary was discarded and repeated.

### Step 2, connections and threads

[Linux x86_64 experiments](https://github.com/darkryh/katalyst/blob/master/harness/native-benchmark/density.md) on one physical core,
two hardware threads and ten PostgreSQL connections. Splitting one native instance into ten
raised CPU time per request from 224 to 413 µs on Netty and 328 to 707 µs on CIO.
Even JSON alone lost 42% and 51% of throughput. More connections recovered only part of the loss.

Five interleaved pairs per setting supported two opt-in changes for this shared host. Netty
`shareWorkGroup` gained 17% at ten native instances and lost 0.6% on one JVM. CIO with shared
I/O parallelism four gained 26% and 62% respectively. Neither setting belongs in the defaults.
Keep the separate JDBC dispatcher limit. At two or four JDBC workers with one connection
and four waiters, four checkouts timed out before a suspended holder could finish.

### Step 3, lighter transactions

One Netty instance, ten PostgreSQL connections, equal shares of `/id`, `/page` and `/write`.
On Linux arm64 in a desktop VM, async-profiler sampled JDK 25 request workers after 45 seconds
of warmup. Each sample went to the nearest library frame. The 100-second CPU recording and a
120-second CPU and allocation recording put Katalyst at 3.20–3.33% of worker CPU, including
2.91–3.02% in transactions. Katalyst accounted for 13.3% of sampled allocation.
The PostgreSQL driver, Hikari and Exposed took 34.2%, 3.9% and 3.0% of worker CPU
and 9.5%, 0.7% and 16.6% of allocation respectively.

Adapters led transaction CPU at 1.01%. Omitting success reports discarded by the manager
cut estimated adapter allocation from 846 to 119 bytes per request. Failure logs still
need elapsed time. UUID generation took 0.84%, telemetry 0.09% and event state 0.02%.
A separate 90-second JFR recording of monitor waits of at least 100 µs found 2.34 seconds
for Katalyst UUIDs, 1.17 seconds for active attempts and 0.28 ms for telemetry, summed across
workers. These wait times can overlap and exclude shorter waits.
The profiles gave little reason to change ID generation, synchronization or event queues.

On Linux x86_64 with the [step 2 CPU layout and tmpfs](https://github.com/darkryh/katalyst/blob/master/harness/native-benchmark/density.md),
five interleaved pairs per runtime used 12 seconds of native or 60 seconds of JVM warmup,
25 seconds with 40 closed-loop users, then 10 seconds at 1,000 requests/s.

| Runtime | Original requests/s, median [range] | Without success reports | Change |
|---|---:|---:|---:|
| Native | 5,552 [5,422–5,568] | 5,549 [5,386–5,665] | −0.05% |
| Default JVM | 5,582 [5,491–5,716] | 5,582 [5,370–5,716] | −0.01% |

All 20 trials completed without errors or dropped arrivals. Both throughput and fixed-rate
p99 ranges overlapped. Neither runtime gained 3% beyond the spread. The adapter change was
reverted. The manager and registry parity tests remain.

### Gates

Measure over at least 30 cold starts plus sustained load, in a Linux container with limited CPU
and memory, against the JVM **with** its trained AOT cache:

| Check | Pass if |
|---|---|
| Start to first database response | At least 30% faster |
| Idle memory | At least 20% lower |
| Throughput | No more than 15% below the JVM |
| JVM users | No more than 3% slower than before this work |
| A real application | Boots, and its main routes work |

If native misses the gates it stays experimental or is dropped. The registry work can still ship for the JVM.

## Findings along the way

- **Locales (milestone 1 review).** The PostgreSQL driver formats a number while connecting, which makes the JDK
  load data for the host language. An image holds only the locales chosen at build time. An ordinary image falls
  back to neutral formatting and works; checked on PostgreSQL with `en-EC`, `es-EC`, `de-DE` and `ar-EG`. An
  image built with `--exact-reachability-metadata` stops instead. GraalVM may make that the default later, so
  the user guide explains `-H:IncludeLocales`. The Jetty check above covers the ordinary fallback.

- **Optional features (milestone 2).** Telemetry, the TUI inspector, `TelemetryStore` and `SchedulerService` are still
  found by constant name, because their modules depend on `katalyst-di`. Each has one fixed metadata entry.
- **Metadata size (milestone 2).** For 500 extra services the generated file went from 1,180 to 162 entries: 3
  generated classes and 159 serializers. No entry names an application type.

- **PostgreSQL startup varies (open, milestone 5).** Native took 268 to 940 ms to the first PostgreSQL response on macOS
  with Docker, against a steady 55 ms on H2. The latest pair was 1,002 ms on the JVM and 849 ms native, which misses the
  30% gate. Find where the time goes, on Linux, before claiming any startup gain with a real database.
- **Value classes with defaults in configuration (fixed, milestone 3).** This was a failed build, on every target, and not a
  fallback to reflection as first written here.
- **What Katalyst now registers for libraries (milestone 3).** The Gradle plugin reads the whole linked classpath and
  generates exact entries for `@Serializable` types (also generic ones and named companions), Exposed column types and DAO
  entities, Netty channel handlers, and the classes and properties that the packaged Logback XML names. Fixed entries
  that no scan can find are shipped by the module that needs them: Netty and Jetty engines, persistence (PostgreSQL arrays
  of up to three dimensions), DI and the web starter (`http` and `https` URLs, for remote keys).
- **Strict images reject some shared metadata (milestone 3).** `--exact-reachability-metadata` on GraalVM 25.0.4 stops with
  "Bulk queries can only be set with 'name'" when a conditional entry names a constructor or method that does not exist. The
  shared metadata for JNA, protobuf 2.5 and Jetty has such entries on JDK 25. Ordinary images accept them. A strict
  build must exclude those modules through `metadataRepository.excludedModules`.
- **Ordinary images (milestone 4).** A probe looked up a method by a name supplied at run time. The JVM invoked it.
  With `-XX:MissingRegistrationReportingMode=Exit`, an ordinary image caught `NoSuchMethodException` and exited 0.
  The strict image reported `MissingReflectionRegistrationError` and exited 172. The runtime flag alone cannot
  enforce registration coverage on Jetty.
- **Coverage (milestone 3).** `harness/native-coverage` runs 21 native checks on Netty (strict) and on Jetty (an ordinary image
  with the official metadata) on macOS arm64. The strict Netty image was also built and checked by hand in a Linux arm64
  container, with epoll, HTTP/2, PostgreSQL and MySQL. Image: 134 MB, 3 to 4 minutes and up to 9 GB of RAM on macOS; 11 minutes with a
  5 GB heap in the container.
- **Strict images and external files.** Logback looks for an external file on the class path first. A strict image stops
  there, because no entry can name a path chosen at run time. An ordinary image continues and reads the file.
- **Strict Netty with H2 (open).** The large Netty coverage build with H2 failed with a compiler error
  ("unpublished allocations" in `MathUtils.generateAlternativeSeed`). It builds without the strict flag.
  The strict CIO coverage image built with H2 2.5.252 on its classpath, so only Netty excludes it.
  The CIO smoke test exercises H2 at run time. Report the Netty build failure to GraalVM.

- **Density benchmark (milestone 5).** Besides one against one, compare one JVM instance with as many native instances
  as fit in the same memory and CPU, with the same total number of database connections.

### User guide findings (milestone 4)

- Apply `org.graalvm.buildtools.native` and run `nativeCompile`. A dependency excluded from `runtimeClasspath` is left out of
  the image too. With `katalyst-starter-observability` the build needs the `google()` repository, as on the JVM.
- Engines: CIO, Netty (HTTP/2, TLS, and the optional epoll and kqueue transports) and Jetty work. Databases:
  PostgreSQL, MySQL, MariaDB and H2 work.
- Logback: the packaged `logback.xml` is read at build time. It can still use variables and properties. An external
  file (`-Dlogback.configurationFile=...`) works with the classes that the packaged configuration names. Logback reports
  any other class and skips it. `<if>` conditions need Janino, which compiles code at run time (not tried).
- Locales: see above, `-H:IncludeLocales`.
- PostgreSQL arrays with more than three dimensions, and classes added to the driver with `addDataType` or `datatype.*`,
  need an entry of the user's own.
- Application code that calls reflection itself needs its own `reachability-metadata.json`, as in any native image.
- Not native limits, but easy to meet here: a DAO entity class must not be private, and Katalyst's WebSocket options have
  no content converter, so `sendSerialized` does not work on the JVM either.

## Rules

- JVM behaviour and public user API do not change. Any public API removal is listed here and in the changelog.
- Every fix and feature has a test that was seen failing first and that runs in CI.
- CIO and Netty tests use strict missing-registration reporting. A missing entry fails the test. Jetty uses
  an ordinary image because of the shared metadata issue above. All engines must pass their feature checks.
- Never publish this branch to the shared `~/.m2` under a released version. Use an isolated local repository.
- No merge and no release from this branch without the maintainer's decision.

## Progress

| Milestone | State |
|---|---|
| 1. Native boot and metadata | Complete on macOS arm64, GraalVM 25.0.4, CIO with PostgreSQL and H2 |
| 2. Registry and direct calls | Complete and reviewed on macOS arm64. Over 3,100 tests on three databases, all engines, 9 of 9 deliberate breaks caught |
| 3. Real application coverage | Complete and reviewed on macOS arm64: 3,159 tests, 21 native checks each on Netty (strict) and Jetty (ordinary). Linux arm64 checked once by hand |
| 4. CI and documentation | Complete and reviewed on macOS arm64: CIO and Netty 21 of 21 (strict), Jetty 23 of 23 (ordinary). The GitHub Linux jobs have not run yet |
| 5. Optimization (Round 2) | Stopped on 2026-12-13 after steps 1 to 3, by decision of the maintainer. No production default changed. Step 4 was stopped before any change, step 5 and the native tuning were not started |

## To resume

1. Check out `exp/graalvm-native` and read this file.
2. GraalVM: Oracle GraalVM 25.0.4 for macOS arm64 is the version measured.
3. Optimization is stopped. Ask the maintainer before continuing with steps 4 and 5.
