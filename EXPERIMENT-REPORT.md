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
`CallableInvoker` for non-direct callable shapes (defaults, non-ABI-safe); Kotlin reflection in `ParameterResolver`
metadata paths that are still shared, the scheduler (runtime discovery, P2), route methods without a direct installer,
migrations/event handler instantiation through the common registrar.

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
- Launch must use the system class loader with an explicit classpath (jar + installDist). Fat/shadow jars, custom loaders,
  IDE native builds use runtime discovery (or fail under strict).
- Plan classpath seal makes a stale plan unusable (fallback), so the task is not cacheable (`@DisableCachingByDefault`).
- Instantiation phase on Telleny got slower than master (429 vs 268 ms) as class loading/JIT cost that previously fell in
  dependency analysis now lands there; `aot-plan-load` is ~46 ms (sample) to ~98 ms (Telleny), dominated by the classpath seal
  and first-use class loading and likely reducible.
- Scheduler, tests, and Shadow are unchanged/deferred. The 30-interleaved-runs gate was not run.

## P2
Dynamic-root relinking; scheduler plan; contributor/optional-module companions resolved in an isolated config; broader direct
ABI support (defaults, non-simple routes); opt-in test plans; Shadow/fat-jar qualification; incremental/cacheable task and
deterministic output; cheaper classpath seal (lazy/size+mtime or manifest hash); reduce aot-plan-load; interleaved 30-run
benchmark vs master; JDK 25 AppCDS/AOT cache (P3).
