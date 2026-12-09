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
  `AotConstructor` / `AotRouteInstaller` SPI, `AotDiscoveryCheck` tool. `bootstrapKatalystContainer` selects the path ONCE before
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
  `harness/check-aot-discovery.py build/install/katalyst-example` passes (10 components, 11 routes, 2 tables, 0 configs).
  `-Dkatalyst.aot.enabled=false` logs runtime path; strict+disabled fails before registration.
- Sample 3-run benchmark (`:memory-profile:startupBenchmark -Pstartup.runs=3`): wall to health 885 ms median; aot-plan-load 46.5,
  aot-preflight 1.2, instantiation 49.7, aot-register 59.4, katalyst-bootstrap 586.7. Not compared with master here.
- Telleny (clone, variant `aot`): `katalystAot` emits 372 components, 35 routes, 85 tables, 20 configs. Boot uses the AOT
  path; registers 372 components, 35 route functions, 85 tables, 39 scheduler jobs; same WARN count as master (16).
  Discovery comparison (`harness/check-aot-discovery.py <installDir>`): identical by name for categories (components, services, repositories,
  event handlers, ktor modules, migrations, hooks), configs, tables, routes (owner, name, descriptor, install order),
  per-component constructor descriptor, aliases, multibindings, dependencies and edges. Only difference: registration/category
  order of 4 names (AiRunLatencyTracker / StoryChapterExportRendererRegistry, CoverDeliveryWorker / StoryStructureService)
  that collide in a Reflections hash bucket. The runtime indexes jars in parallel into HashSets, so the relative order
  of colliding names is scheduling-dependent in runtime discovery itself (observed stable only by timing); the discovery comparison tool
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
`installDist`; run the generated start script. Discovery comparison: `python3 harness/check-aot-discovery.py server/app/build/install/app`.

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
   pre-filter, computed from class files and compared by `AotDiscoveryCheck`); `registerInstance` DEBUG arguments only built when DEBUG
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

### Discovery comparison and tests
- Library `./gradlew test apiCheck`: BUILD SUCCESSFUL, 2689 tests, 0 failures (no `.api` change). `katalyst-aot` tests now cover the
  defaults constructor (single and mixed bound/unbound, primitives), the same-package helper for private nested classes, the
  private-constructor and value-class fallbacks, and the property-injection superset.
- `harness/check-aot-discovery.py` Telleny: passed (372 components, 35 routes, 85 tables, 20 configs; 372 direct, 0 reflective; only the
  known 4 hash-collision ordering names). Sample: passed, 10 components, 11 routes, 2 tables; sample tests 27/27.
- `AotDiscoveryCheck` now also asserts that a component the linker rules out of property injection is one the runtime pre-filter rules out.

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
- Verified on Telleny: `shadowJar` seals (84-135 ms); `java -jar` logs `Katalyst discovery path: AOT`; AotDiscoveryCheck on the jar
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
detection, blocked/relocated archive). Sample 27/27 and boots on the AOT path; `harness/check-aot-discovery.py` accepts a fat jar.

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

### Discovery comparison
- Sample: plan matches runtime discovery; scheduler 3 services planned, 2 candidates, 2 direct sites.
- Telleny: `Katalyst AOT discovery check passed: 372 components, 35 routes, 85 tables, 20 configs (20 generated binders, 40 compared)`;
  scheduler: 254 services planned (0 left to runtime), 39 candidates, 0 private, 39 accepted, 39 direct call sites.
  Config comparison binds each type through both paths with a recording provider and compares outcome and provider call sequence.

### Tests
Library `./gradlew test apiCheck`: BUILD SUCCESSFUL, 2716 tests, 0 failures (21 new): `GeneratedConfigBindingTest` (4: every accepted
fixture x 5 scenarios compared on outcome and provider calls, 34-parameter defaults, fallback reasons, ConfigBinder error text),
`PlanRoundTripTest` (2), `SchedulerAotPlanTest` (5: planned vs dynamic boot identical in logs/order/requests, mixed plan, corrupt
section, call-site shapes, discovery comparison tool) and `SchedulerInitializerPlannedContractTest` (10: the whole existing discovery contract run
again over the plan). Sample 27/27, boots on the AOT path. No public API dump changes (apiCheck passes).

### Limitations / open issues
- The 30-interleaved-run gate was not run; smoke boots are 3 runs.
- Migrations and websockets have no discovery to move, so they have no contributor.
- `AotPlanAccess.installForTesting` is a test hook on a public object in `katalyst-di`.
- Overloaded scheduler methods run in descriptor order on the plan path versus unspecified reflection order dynamically.

## P2c: dynamic roots, opt-in test plans, broader direct-call ABI, heap

### Dynamic scan roots (re-link from indexed facts)
- The plan is still linked for the detected `scanPackages` roots R0. When the actual roots R at boot differ and every root of R equals or
  is a sub-package of a root of R0 (`PlanRelink.covers`), `LoadedPlan.load` re-links instead of falling back; anything not covered
  (wider, disjoint, empty) falls back to runtime discovery exactly as before. The log line gains a suffix:
  `Katalyst discovery path: AOT (re-linked for scan packages [...])`.
- `katalystAot` also writes `META-INF/katalyst/boot-index.bin` (`ViewIndex`, read only when re-linking): the scanned class stream in the
  exact order the linker fed it (class, parents, annotations), per archive the package directory entries that make a root visible to
  package scanning, and supertype/runtime-annotation facts for every class reachable as a supertype. Telleny: 634 KB (75 KB
  compressed) next to a 324 KB plan; exact-root boots never open it.
- No logic is duplicated: the build's `PackageView` now builds the index and delegates every query to `PackageViewModel` (same
  insertion-order-sensitive hash sets and breadth-first walk), and `PlanLinking` (selection, analyzer providers, open requirements,
  Kahn order, cycle check) is the one routine used by both the build and `PlanRelink`. Per-component facts, call sites and config
  binders are root independent and reused; the scheduler section is keyed by class, so extra planned services are ignored.
- Tests (`PlanRelinkTest`): plans re-linked from a wide plan equal plans linked directly for six root sets (single, nested, mixed), a
  jar without a directory entry for a package is invisible exactly as in package scanning, index round trip, coverage rules.
- Discovery comparison (`harness/check-aot-discovery.py <install|jar> <packages...>` now re-links and compares with runtime discovery): sample for
  `service+domain`, `service+routes`, `routes+domain+infra`, `api`; Telleny thin install and shadowJar for `billing`, `chat+routes`,
  `auth+user+writing+config`, `common`, `billing+chat` - all passed (components, routes, tables, configs, order, edges). Re-link cost on Telleny
  (550 jars, cold JVM): 10.7-12.1 ms.

### Opt-in test plans
- Opt in with `katalystAot { testPlans = true }` or `-Pkatalyst.aot.testPlans=true` (default off, then nothing changes). The plugin registers
  `katalystAotTest` (cacheable, same task type) linking from the effective test runtime classpath: application = test + main class
  directories, dependencies = the rest of `test.runtimeClasspath` in order. Roots are the union of every literal
  `scan(...)` call of `katalystTestEnvironment` / `katalystTestApplication` found in test classes (a non-literal `scan` disables the plan);
  each boot is re-linked for the packages it actually scans. Output (`build/generated/katalyst/aot/test`) is put at the front of the `test` task
  classpath only, and the task gets `-Dkatalyst.aot.test.plans=true`; production entry points are untouched.
- Runtime: `bootstrapKatalystTestContainer` selects the plan only when that property is `true`; otherwise it logs
  `runtime (test bootstrap)` as before. Gradle's worker puts `gradle-worker.jar` first on `java.class.path`; it is excluded from the
  application fingerprint in test mode (it holds no application classes). A stale or mismatching plan falls back with a reason.
- Sample (`samples/katalyst-example`): 27/27 in default mode (17 boots log `runtime (test bootstrap)`), 27/27 with test plans (17 boots log
  `AOT`, 0 other).

### Broader direct-call ABI
- Now direct (no kotlin-reflect, no `CallableInvoker`): constructors with non-null, non-optional value-class parameters (the compiler's
  `(…, DefaultConstructorMarker)` form; the argument is unboxed with `unbox-impl`), private Kotlin constructors that have the compiler's public synthetic
  accessor (legal JVM access), and Java classes (single unambiguous fewest-parameter constructor, public or same-package helper, `@InjectNamed`
  qualifiers, parameters named `argN` like kotlin-reflect, platform types non-nullable like kotlin-reflect; `@Nullable` annotations are ignored by
  kotlin-reflect too).
- Deliberately still reflective, with the reflective path unchanged so behaviour is identical by construction: Kotlin inner classes ("inner class
  receiver"), private constructors without an accessor ("JVM access"), nullable or optional value-class parameters, Java classes with several
  constructors of the minimal parameter count (declaration order is not guaranteed by the JVM), Java enums/inner classes/arrays/private constructors.
- `GeneratedConstructorInvocationTest` runs each direct shape against the reflective call (same instance fields, same container requests and order, same failure
  chain with nothing bound) for value classes (String and Int underlying), accessor-reached private constructor, Java single/qualified/nullable-annotated/package-private;
  `shapes without a legal direct call stay reflective` pins the fallback reasons. Telleny and the sample were already 100% direct (372/372, 10/10); nothing changed there.

### Heap investigation (Telleny, thin install)
Measured with `jcmd GC.heap_info` right after boot (the benchmark's "used heap", no GC, so it counts garbage) and `GC.class_histogram`
(forces a full GC: live data), same JVM and database.
| build | used heap, no GC (MiB) | live after GC (histogram total) |
| --- | ---: | ---: |
| idx variant (earlier summary) | 70 | n/a |
| P2a (6fdb0f1, rebuilt for this) | 86.5 (86.3-87.8) | 40.1 MB, 591,468 objects |
| P2b/P2c | 56.2-56.5 | 36.0 MB, 587,883 objects |
| runtime discovery (`-Dkatalyst.aot.enabled=false`, same install) | 98 (single sample) | 58.3 MB, 1,062,900 objects |
- The 86 vs 70 gap was not retained data and not ours to hold: live data was only 4 MB higher than today, and most of the 30 MiB drop is garbage that
  kotlin-reflect produced on first use in the scheduler phase and in `ConfigBinder` (P2a-to-P2c live histogram: 4,500 fewer `Method`, 12,000 fewer
  `ArrayList`, 8,000 fewer `SafePublicationLazyImpl`, 1,900 fewer protobuf `Type` records); P2b removed those phases' reflection.
- Retained AOT-specific data is negligible: 372 `PlanComponent` (17.8 KB), 792 `PlanDependency` (25 KB), 35 `PlanRoute`, one `PlanData`/`ClasspathSeal`
  (the index is not loaded on exact-root boots). The class prefetch thread (`-Dkatalyst.aot.prefetch=false` turns it off) does not cost heap: live
  35.7-36.0 MB with it, 35.9-36.1 MB without; used 60.7-61.5 MB with, 62.9-65.1 MB without (same sampler); and it saves about 40 ms (1537-1559 vs 1582-1605 ms).
- Nothing to fix in our code: AOT retains 22 MB less than runtime discovery.

### Verification
- Library `./gradlew test apiCheck`: BUILD SUCCESSFUL, 2723 tests, 0 failures (+7: `PlanRelinkTest` 4, `GeneratedConstructorInvocationTest` 4, minus one test replaced by the latter); no `.api` change.
- Sample: 27/27 default, 27/27 with test plans; boots on the AOT path; the discovery comparison passes (exact and four narrower root sets).
- Telleny (thin and shadowJar): the discovery comparison passes for exact and narrower roots (372 components / 35 routes / 85 tables / 20 configs; 372 direct, 0 reflective);
  shadowJar seals (105 ms) and `java -jar` logs `Katalyst discovery path: AOT` (wall 1443-1563 ms, 39 jobs, 0 rejections, 16 WARN/ERROR as on master).
- Telleny smoke (3 runs after 2 warmups, label p2c-prefetch-on): wall median 1565 ms (1561-1576) vs 1567 in P2b; aot-plan-load 16.7-17.3, preflight 6.2-6.5, config-binding 10.2-10.9,
  aot-register 331-335, scheduler-discovery 1.7, katalyst-bootstrap 1314-1337. An earlier 3-run set on a busy machine (p2c-final) read 1623-1837.

### Open issues
- Re-link requires the boot-index resource beside the plan and only covers roots at or below the detected ones; wider roots fall back.
- Test plans: a `scan(...)` argument that is not a literal array disables the whole test plan; contributors resolve from the main runtime classpath only.
- The Java tie rule (several minimal constructors stay reflective) is conservative; kotlin-reflect's `constructors` order was declaration order in the probe but is not guaranteed.
- The 30-interleaved-run gate was not run.

## Step 4 — runtime discovery deleted
- Deleted: `katalyst-scanner`, `tools/katalyst-analysis`, Reflections/javassist, `DependencyAnalyzer`, `ComponentOrderComputer`, `RuntimeDiscoverySnapshot`, `AotDiscoveryCheck`, the runtime
  branches of `AutoBindingRegistrar`/`ComponentRegistrationOrchestrator`, `LoadedPlan.preflight`, `ConfigBinder` package discovery (`bindAll`, `discoverConfigTypes`), the scheduler dynamic path
  and the `katalyst.aot.enabled`/`strict` toggles. Plan-only boot is the only behaviour. 169 files, +735/-13455 lines.
- Behaviour notes: empty `scanPackages` is a build error; opaque roots need the Gradle `scanPackages` setting; membership is independent of directory entries; applications must be built with the plugin
  or CLI; IDE runs go through Gradle; Shadow `relocate`/`minimize` are unsupported; unsupported config or scheduler shapes are build errors.
- `harness/dump-aot-plan.py` (and `PlannedDiscoverySnapshot.main`) render the plan in the golden line format; `katalyst-graph.json` now carries duplicate-binding, missing-dependency and
  uninstantiable-type diagnostics.
- Removed public API: `ConfigBinder.bindAll/discoverConfigTypes`, `ComponentOrderComputer`, `DependencyAnalyzer`, `DiscoverySnapshot(+Builder)`, `ComponentRegistrationOrchestrator` scan constructors and `registerAllWithValidation`.
- kotlin-reflect remains in `katalyst-di`, `katalyst-config-provider`, `katalyst-events-bus` and `katalyst-testing-core` only.
