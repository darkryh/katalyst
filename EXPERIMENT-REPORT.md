# Katalyst AOT experiment (branch exp/aot, version 1.0.0-beta05-aot) — P1

## Design
- A Gradle task `katalystAot` (plugin id `io.github.darkryh.katalyst.aot`, applied by the main `io.github.darkryh.katalyst`
  plugin, application module only) runs after compilation. Inputs: application class dirs plus the full ordered runtime
  classpath (published and runtimeOnly jars). Output (`build/generated/katalyst/aot/main`) is added to `jar`, `installDist`
  and `run`; test classpaths never receive it. `build/katalyst/katalyst-graph.json` is an IDE graph export.
- `aot/katalyst-aot` (build time only, never on the app runtime classpath): ASM class facts, Kotlin metadata
  (`kotlin-metadata-jvm`), a `PackageView` that mirrors the Reflections subtype/annotation views, a linker applying the
  current discovery rules, graph/cycle check + ordering, and an ASM emitter (direct constructor call sites and route
  installers). The build fails only on a provable cycle or ordering failure.
- `katalyst-discovery-model`: pure rules shared by runtime and AOT (category markers, alias rules, route DSL shape,
  topological ordering, binary plan format, classpath seal) so the two cannot drift.
- `katalyst-di` (`io.github.darkryh.katalyst.di.aot`, `@KatalystInternalApi`): `LoadedPlan` (select/load/preflight),
  `AotConstructor` / `AotRouteInstaller` SPI, `AotParity` tool. `bootstrapKatalystContainer` selects the path ONCE before
  registration (`select`), then `registerPlan` replaces `registerAllWithValidation`; lifecycle, hooks, diagnostics and
  cleanup are the existing code. Generated constructors resolve parameters through `ParameterResolver` (same qualifier,
  nullable and failure semantics).
- Path selection: plan used only if present, same format version, JVM feature version equal, system class loader launch,
  scan packages equal the plan's detected roots, and the classpath seal (app + ordered dependency fingerprints) matches.
  Otherwise runtime discovery with one log line (`Katalyst discovery path: AOT | runtime (<reason>)`). Strict:
  `-Dkatalyst.aot.strict=true` / `KATALYST_AOT_STRICT=true` fails before registration. `-Dkatalyst.aot.enabled=false`
  disables. Tests (`bootstrapKatalystTestContainer`) always use runtime discovery.
- Preflight (`aot-preflight`) checks open requirements (manual beans/features) with the existing diagnostic formatter.
- Phases on the AOT path: `aot-plan-load`, `aot-preflight`, `instantiation`, `aot-register`, `scheduler-discovery`;
  `classpath-index`, `component-discovery`, `config-discovery`, `dependency-analysis`, `table-discovery`,
  `route-discovery` no longer run (no Reflections index is built at boot).

## What still uses reflection
Class.forName (non-initializing) for component/table/config types; `ConfigBinder` (config binding stays live);
`CallableInvoker` only for shapes the emitter cannot call directly (value-class/adapted parameters, inner classes,
private constructors, Java classes; zero on Telleny and the sample, see the optimization round); Kotlin reflection in
the scheduler (runtime discovery, P2) and `ConfigBinder`; route methods without a direct installer.

## Verification
- Library `./gradlew test apiCheck`: BUILD SUCCESSFUL, 2686 tests, 0 failures, 0 skipped (XML result sum). No existing test was
  modified; added `GeneratedConstructorTest`. Only test-support change: `KatalystTestEnvironment` calls
  `bootstrapKatalystTestContainer` so test environments keep runtime discovery (the characterization tests keep their meaning).
- Published to ~/.m2 as 1.0.0-beta05-aot (plugin marker `io.github.darkryh.katalyst.aot` present).
- Sample (`samples/katalyst-example`): boots with `Katalyst discovery path: AOT`; 27/27 tests pass (runtime discovery);
  `harness/aot-parity.py build/install/katalyst-example` passes (10 components, 11 routes, 2 tables, 0 configs).
  `-Dkatalyst.aot.enabled=false` logs runtime path; strict+disabled fails before registration.
- Sample 3-run benchmark (`:memory-profile:startupBenchmark -Pstartup.runs=3`): wall to health 885 ms median; aot-plan-load 46.5,
  aot-preflight 1.2, instantiation 49.7, aot-register 59.4, katalyst-bootstrap 586.7. Not compared with master here.
- Telleny (clone, variant `aot`): `katalystAot` emits 372 components, 35 routes, 85 tables, 20 configs. Boot uses the AOT
  path; registers 372 components, 35 route functions, 85 tables, 39 scheduler jobs; same WARN count as master (16).
  Parity (`harness/aot-parity.py <installDir>`): identical by name for categories (components, services, repositories,
  event handlers, ktor modules, migrations, hooks), configs, tables, routes (owner, name, descriptor, install order),
  per-component constructor descriptor, aliases, multibindings, dependencies and edges. Only difference: registration/category
  order of 4 names (AiRunLatencyTracker / StoryChapterExportRendererRegistry, CoverDeliveryWorker / StoryStructureService)
  that collide in a Reflections hash bucket. The runtime indexes jars in parallel into HashSets, so the relative order
  of colliding names is scheduling-dependent in runtime discovery itself (observed stable only by timing); the parity tool
  requires identical membership, and ignores relative position only of such names (it prints them).
- Telleny smoke (label aot-smoke, 1 run, no warmup): 1985.8 ms to HTTP 200. Quick 3 runs after 1 warmup (aot-3): median
  1907.4 ms (min 1893.8, max 1908.1) vs 2232.5 ms master baseline (earlier 10-run summary) — about 325 ms. These are
  small samples, not the P1 gate benchmark. katalyst-bootstrap 1707 ms vs master ~2018 ms (run 3 each). Phases (AOT run 3):
  aot-plan-load 98.5, aot-preflight 44.9, instantiation 428.9, aot-register 536.8 (includes instantiation), scheduler 64.0.
  Master: classpath-index 239, component-discovery 48, config 2.3, dependency-analysis 234, instantiation 268, table 26,
  route 50.

## Telleny setup
One plugin line in `server/app/build.gradle.kts` (after `telleny.ktor-app`):
`id("io.github.darkryh.katalyst.aot") version "<katalyst version>"` (the main katalyst plugin also applies it). Build with
`installDist`; run the generated start script. Parity: `python3 harness/aot-parity.py server/app/build/install/app`.

## Limitations
- Plan is bound to the detected `scanPackages` literal roots (single literal view); other roots fall back to runtime.
- Launch must use the system class loader with an explicit classpath (jar + installDist) or a sealed single archive
  (P2a). Custom loaders and IDE native builds use runtime discovery (or fail under strict).
- (Fixed in P2a) the task was not cacheable and a rebuilt dependency jar with the same name and size was not detected.
- (Fixed in the optimization round below) instantiation was slower than master (429 vs 268 ms) and `aot-plan-load` took
  ~98 ms on Telleny.
- Scheduler and tests are unchanged/deferred (Shadow: see P2a). The 30-interleaved-runs gate was not run.

## P2
Dynamic-root relinking; scheduler plan; contributor/optional-module companions resolved in an isolated config; broader direct
ABI support (value-class/adapted parameters, non-simple routes); opt-in test plans; Shadow/fat-jar qualification; incremental/cacheable task and
deterministic output; interleaved 30-run
benchmark vs master; JDK 25 AppCDS/AOT cache (P3).

## Optimization round (Telleny full boot)

### Profile of the first P1 build (JFR settings=profile, 1 ms sampling request, 3 boots, class-load events)
| Item | Finding |
| --- | --- |
| aot-plan-load 84-98 ms | ~90% in `ClasspathSeal.compute`: reads the central directory of all ~200 dependency jars, hashes every entry; plan decode is ~3 ms |
| aot-preflight 44 ms | 36 ms is `Class.forName` of ~300 distinct dependency types (work that moves, not disappears); 6 ms is 308 container probes (each absent type creates two exceptions); every dependency occurrence was loaded and probed again |
| instantiation 419-429 ms | 59+2+57 Kotlin-default components and 9 private nested repositories (about 125 of 372) went through `AutoBindingRegistrar.instantiate` -> `CallableInvoker.callBy` -> kotlin-reflect `selectConstructor` (`KClassImpl.kmClass`, descriptors): ~250 of the 420 ms. The rest is user constructors |
| per-component class | 372 + 35 one-method generated classes, each defined and instantiated reflectively |
| aot-register minus instantiation (~107 ms) | table validation `kClass.supertypes` (kotlin-reflect, ~90 ms for 85 tables), `ConfigBinder.bindAll` ~45 ms, per-bean `qualifiedName` strings built for DEBUG logs, `mayDeclareWellKnownProperty` scans of each class hierarchy |
| remaining user code (inherent) | `WalletLedgerTable.<clinit>` Exposed ~40 ms, `HmacJwtTokenService` (JWT verifier, Jackson ObjectMapper init) ~47 ms, `EmailMessages.load` ~22 ms, pricing catalog JSON ~18 ms, docx parser, MaxMind reader, Caffeine |

### Changes
1. Direct calls for every constructor shape that has a public JVM entry: Kotlin defaults use the synthetic `$default`
   constructor (branch-free skip mask from `aotSkipBit`, optional parameters resolved by the same `ParameterResolver` policy and
   returned as a sentinel); non-public owners (private nested classes) get a tiny same-package access helper; parameter types the
   generated code cannot name fall back (`JVM access`). Telleny: 372 direct, 0 reflective (was ~125 reflective).
2. One generated class `KatalystCallSites` (tableswitch dispatch, private static method per site) instead of 407 classes;
   plan format v2 stores indexes. The owner description string is only built on failure.
3. Seal v2: dependencies sealed by file name + length (directories by content), launch classpath split without opening any
   dependency jar (thin-jar `Class-Path` launches still take the full path); first plan resource only (must live in the
   application part). `aot-plan-load` 84-98 -> 15 ms. Trade-off: a dependency jar rebuilt with the same name and size but different
   classes is no longer detected; the application classes themselves stay content-fingerprinted. Verified: appending a byte to a
   dependency jar makes the boot fall back to runtime discovery with the seal message.
4. Preflight: each distinct dependency type is loaded and probed once (first-use order); plus a daemon thread loads (never
   initializes) all plan classes while the main thread opens the database. Preflight 44 -> 7 ms.
5. Well-known property injection is skipped for components the linker proved cannot match (same superset predicate as the runtime
   pre-filter, computed from class files and compared by `AotParity`); `registerInstance` DEBUG arguments only built when DEBUG
   is on; table `Identifiable` validation reads the JVM generic signature (kotlin-reflect only for wildcards/type variables).

### Before / after (Telleny, label aot-opt: 5 runs after 2 warmups, fresh JVM each, wall to first HTTP 200)
| Metric | P1 build (aot-3, 3 runs) | optimized (aot-opt, 5 runs) |
| --- | ---: | ---: |
| wall to HTTP 200, median (min-max) | 1907 (1894-1908) | 1576 (1574-1595) |
| aot-plan-load | 98.5 | 15.4 |
| aot-preflight | 44.9 | 6.8 |
| instantiation (372 components) | 428.9 | 271.7-290.0 |
| aot-register (includes instantiation, tables, config binding) | 536.8 | 340-362 |
| scheduler-discovery (after ready, unchanged runtime scan) | 64.0 | 101-107 |
| katalyst-bootstrap | 1707 | 1435-1454 |
| used heap after boot (MiB) | n/a | 86.3 |
Master baseline from the earlier 10-run summary: 2233 ms wall, build-time index 1926 ms (not re-run here). The scheduler
phase grew because its `KClass.functions` use now pays kotlin-reflect's first-use warm-up that the old reflective constructor path
used to pay earlier; it runs in the ready hook, so total wall still fell by about 330 ms.

### Parity and tests
- Library `./gradlew test apiCheck`: BUILD SUCCESSFUL, 2689 tests, 0 failures (no `.api` change). `katalyst-aot` tests now cover the
  defaults constructor (single and mixed bound/unbound, primitives), the same-package helper for private nested classes, the
  private-constructor and value-class fallbacks, and the property-injection superset.
- `harness/aot-parity.py` Telleny: passed (372 components, 35 routes, 85 tables, 20 configs; 372 direct, 0 reflective; only the
  known 4 hash-collision ordering names). Sample: passed, 10 components, 11 routes, 2 tables; sample tests 27/27.
- `AotParity` now also asserts that a component the linker rules out of property injection is one the runtime pre-filter rules out.

### Remaining cost and whether it is inherent
- Instantiation ~275-290 ms: user constructors and first-use initialization of third-party code (Exposed tables, JWT/Jackson,
  properties/JSON loading). Inherent to the application; no framework reflection is left in this phase.
- Config binding ~45 ms (`ConfigBinder`, kotlin-reflect, shared with the runtime path) and the scheduler scan (~100 ms, after
  ready) are the remaining framework-side reflection; both are P2 candidates (build-time config binders, scheduler plan).
- Preflight 7 ms and plan load 15 ms are near the floor (probes of live bindings must stay; seal is stat-only).
- The prefetch thread assumes a spare core; on one CPU it only reorders class loading.


## P2a: packaging and build correctness

### Shadow / fat jar (Telleny deploys `shadowJar`, 230 MB, 110,636 entries, zip64)
- The plugin recognises any `ShadowJar` task (by type, both plugin ids, no user configuration): it adds the plan output to
  the archive and, as the archive task's last action (so the recorded task outputs include it), runs `ArchiveSeal.seal`.
- Seal design. The plan is linked against the thin classpath, so the build proves the final archive holds exactly the class
  entries the plan was linked against: `ClasspathSeal.linkedArchive` is a SHA-256 over every class entry (name, CRC-32, size;
  first-on-classpath wins; `module-info` ignored) plus which scanned root packages are visible as directory entries; the
  plan stores it (plan format v3: `archive`, `archiveNote`), the build recomputes it over the final archive from its central
  directory and compares, and also requires every generated file (plan, call-site table, access helpers) to be present
  unchanged. Only then is a checksum of the archive's raw central directory (CRC-32 + length) written into the zip
  end-of-central-directory comment (outside the directory, so no entry changes). If the proof fails, a `blocked:<reason>`
  comment is written and the build logs a warning.
- Boot (`LoadedPlan.load`): a single-jar classpath (Class-Path chase finds one jar) is verified with one positioned read of the
  central directory and one CRC-32 (archive seal 3.6 ms on Telleny, `aot-plan-load` 7.7-8.0 ms); no seal, a blocked seal or a
  seal that no longer matches (archive rewritten, entry added) gives runtime discovery with a reason, or a failure under
  strict. Relocation, `minimize()`, exclusions, a different duplicate winner, or classes in a package-invisible jar that a
  single archive would make visible (`archiveNote`) are all detected this way. Not implemented: generating against the final
  bytes (relocated/minimized jars use runtime discovery).
- Verified on Telleny: `shadowJar` seals (84-135 ms); `java -jar` logs `Katalyst discovery path: AOT`; AotParity on the jar
  passes (372/35/85/20, 372 direct); relocating `com.fasterxml.jackson` makes the build warn and the boot log
  `runtime (archive was built without a usable plan: archive classes differ ...)` (app boots normally), strict mode fails
  before registration; appending one entry to a sealed jar gives `archive was modified after it was sealed`.

### Thin-layout dependency fingerprint
- Each dependency jar is now sealed by name, length and a CRC-32 (+ length) of its raw zip central directory (which holds every
  entry's name, CRC-32, sizes and timestamps), read with one positioned read and never inflated. Reads run on up to 3 extra
  daemon threads (per-file open/read syscalls dominate on macOS). The application-part fingerprint dropped SHA-256 for
  CRC-32/Adler-32 so that no security provider is initialised on the boot path.
- Telleny (550 dependency entries, 12.07 MB of central directories): seal 12.0 ms (previously name+length: 4.7 ms, measured by a
  temporary switch), `aot-plan-load` 16-17 ms (name+length variant 9.1 ms; the P1-optimized build was 15.5 ms because its
  SHA-256 init, now removed, hid inside the same phase). Verified: a copied sample install with one flipped central-directory
  CRC byte in one jar (same name and length) boots with `runtime (runtime classpath differs from the linked application)`.

### `katalystAot` task
- `@CacheableTask`; `applicationClasses` is `@Classpath` (resources are no longer an input); runtime artifacts are `@InputFiles`
  with `NAME_ONLY` path sensitivity (exact bytes, because the seal records name, length and central-directory checksum) plus an
  ordered `runtimeOrder` input (file-name order is part of discovery); `javaVersion`. No `Project` access at execution; the
  shadow action is a plain `Action` holding a `File`. Configuration cache: entry stored and reused on Telleny and the sample.
  Build cache: `FROM-CACHE` after `clean` on Telleny.
- Determinism: dependency-directory class walks are sorted; tests prove identical plan/call-site/graph bytes for identical inputs
  from a different directory, and that deleted classes disappear and stale output files are removed. On Telleny two clean
  regenerations give identical output hashes, and an unchanged plan keeps `jar`/`shadowJar` up to date.
- Build times (Telleny clone, 551 jars, 372 components; Gradle wall, everything else up to date): clean `katalystAot` 450-760 ms of
  task time (2.7 s wall including configuration); no-op (UP-TO-DATE) 2.2 s wall including configuration (entry stored); a forced
  regeneration with the configuration cache reused 0.96 s wall; body change in one source file: `compileKotlin` + `katalystAot` (590 ms) + `jar` + `installDist` 2.1 s wall;
  comment-only change: `katalystAot` UP-TO-DATE (classpath-normalized inputs unchanged); `shadowJar` seal 84-135 ms.
  Per-artifact fact caching was not added: the whole task is under 1 s on Telleny.

### Tests
Library `./gradlew test apiCheck`: BUILD SUCCESSFUL, 2695 tests, 0 failures (6 new in `PlanPackagingTest`: determinism, deleted classes,
same-name-and-length rebuilt jar, central-directory reader with 70,000 entries and comment, fat archive seal and tamper
detection, blocked/relocated archive). Sample 27/27 and boots on the AOT path; `harness/aot-parity.py` accepts a fat jar.

## P2b: build-time config binding and the optional-module contributor SPI

### Config binding
- `katalystAot` generates `KatalystConfigBinders` (`AotConfigBinders`) for `@ConfigPrefix`/`@ConfigKey`/`ConfigBinding` types: one static
  binder per type plus a `tableswitch` entry. Plan format v4 stores `configBinders` (aligned with `configs`; -1 = bind through the
  unchanged reflective `ConfigBinder`) and opaque `sections`.
- Same semantics by construction: typed reads call `ConfigAot` helpers which share `ConfigValues` with `ConfigBinder` (type coercion,
  kebab keys including near-miss warnings, enum/Duration/list parsing, required-missing errors). The constructor call is wrapped to
  reproduce `Invalid configuration X: ...` (`@ConfigPrefix`) or the `ConfigBinding` invocation wrapper; Kotlin defaults use the
  `$default` constructor with mask words (more than 32 optional parameters tested); `Duration` value-class parameters are unboxed.
- Types the linker cannot bind faithfully (unsupported parameter types, `List<Int>`, no prefix/key, non-public class or constructor,
  `ConfigBinding` without a single `ConfigProvider` constructor) keep `-1` with a recorded reason and use `ConfigBinder` at runtime.

### Contributor SPI and the scheduler contributor
- New `katalyst-aot-spi` (`AotContributor`, `AotContext`, `AotContribution`, `KotlinFacts`) and `katalyst-scheduler-aot`. An optional
  module ships `META-INF/katalyst/aot-contributor.properties` in its runtime jar; the Gradle plugin resolves the companion artifact
  into the isolated `katalystAotContributors` configuration and the linker runs it in a separate class loader (shared parent only for
  spi, discovery-model, conventions, asm, kotlin, kotlinx). Output (a section plus generated classes) is written beside the plan so the
  shadow seal covers it. Core never references the scheduler; build tools are not on the application runtime classpath.
- Scheduler section: per service, candidate methods with Kotlin name, JVM ref, private flag, bytecode-proof verdict plus visited refs
  (for delegation-target suppression, computed at runtime), direct call-site index, suspend flag, parameters (type/qualifier/nullable).
  The proof algorithm is shared (`SchedulerBytecode`, discovery-model) between build side and the dynamic runtime path.
- Runtime: services in the plan use no kotlin-reflect and no ASM; a service whose class is outside the plan, or an unreadable section
  (WARN), uses the unchanged dynamic path. Candidates sort by (class, method name); overloads tie in the dynamic path (reflection order)
  and by descriptor in the plan (deterministic). Methods with Kotlin defaults, protected or private stay reflective.

### Telleny smoke boot (3 runs, 372 components / 35 routes / 85 tables / 39 jobs)
| phase | before (P2a) | after (P2b) |
| --- | ---: | ---: |
| config-binding (20 types) | 29.4-34.5 ms (median 32.4) | 10.1-10.3 ms |
| scheduler-discovery (39 jobs) | 99.5-105.1 ms (median 104.4) | 1.7-1.9 ms |
| aot-register | 338-346 ms | 336-339 ms |
| katalyst-bootstrap | ~1424-1446 ms | 1313-1346 ms |
| wall to HTTP 200 (median) | 1577 | 1567 |
Scheduler: 39 registrations, 0 rejections, 0 failures both ways; WARN/ERROR lines identical (modulo worker thread name).

### Parity
- Sample: plan matches runtime discovery; scheduler 3 services planned, 2 candidates, 2 direct sites.
- Telleny: `Katalyst AOT parity passed: 372 components, 35 routes, 85 tables, 20 configs (20 generated binders, 40 compared)`;
  scheduler: 254 services planned (0 left to runtime), 39 candidates, 0 private, 39 accepted, 39 direct call sites.
  Config comparison binds each type through both paths with a recording provider and compares outcome and provider call sequence.

### Tests
Library `./gradlew test apiCheck`: BUILD SUCCESSFUL, 2716 tests, 0 failures (21 new): `ConfigBinderParityTest` (4: every accepted
fixture x 5 scenarios compared on outcome and provider calls, 34-parameter defaults, fallback reasons, ConfigBinder error text),
`PlanRoundTripTest` (2), `SchedulerAotPlanTest` (5: planned vs dynamic boot identical in logs/order/requests, mixed plan, corrupt
section, call-site shapes, parity tool) and `SchedulerInitializerPlannedContractTest` (10: the whole existing discovery contract run
again over the plan). Sample 27/27, boots on the AOT path. No public API dump changes (apiCheck passes).

### Limitations / open issues
- The 30-interleaved-run gate was not run; smoke boots are 3 runs.
- Migrations and websockets have no discovery to move, so they have no contributor.
- `AotPlanAccess.installForTesting` is a test hook on a public object in `katalyst-di`.
- Overloaded scheduler methods run in descriptor order on the plan path versus unspecified reflection order dynamically.
