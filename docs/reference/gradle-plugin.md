# Gradle plugin

The plugin links the boot plan at build time. Apply it once, in the module that holds the
application (or, in library mode, in a module that only tests Katalyst code).

```kotlin
plugins { id("io.github.darkryh.katalyst") }   // Kotlin JVM, serialization, application, linking
```

`id("io.github.darkryh.katalyst.aot")` applies only the linking to a build that already has
the plugins it needs.

## What it wires

| Mode | Trigger | Result |
|---|---|---|
| Application | `application` plugin | `katalystAot` links the launch of `application.mainClass`. Its output is a task-built directory on `main.output`, so `jar`, `run`, `installDist`/`distZip` and any packager that takes the output see the plan. |
| Library | `java-library` applied before `io.github.darkryh.katalyst` | No application wiring. Test plans only. |
| Tests | every `Test` task, both modes | `katalystAot<Task>` (`katalystAotTest`, `katalystAotIntegrationTest`, ...) links that task's effective classpath, including test-only dependencies and optional-module companions found on it. The plan is first on the task's classpath. |

## Behaviour and limits

Boot reads the plan and nothing else: there is no classpath scanning and no runtime fallback, so a
missing or stale plan is a boot error.

- An empty or omitted `scanPackages` is a build error.
- A root the linker cannot resolve from the entry point (an opaque root) must be declared with
  `katalyst { scanPackages = ... }`.
- Membership of a package does not depend on directory entries: a class belongs to a root by its
  name, so jars without directory entries link the same as exploded directories.
- The application must be built with the plugin (or the CLI); a plain `java -cp` of an unlinked
  build has no plan and fails at boot.
- Run from the IDE through Gradle (`run` / the Gradle run configuration), not a bare IDE launcher,
  so the plan is on the classpath.
- Shadow `relocate(...)` and `minimize()` are unsupported: they change the linked classes and fail
  the task.
- Dependency cycles (`Katalyst dependency cycle: A -> B -> A`), types that cannot be constructed,
  and `@ConfigPrefix` classes the linker cannot build are build errors that name the class.
- A missing dependency (no component provides a constructor parameter's type) fails at boot,
  before the server accepts traffic: `Missing dependency: X requires Y (param 'y')`. A scheduler
  method that breaks the contract (for example a private one) is skipped at boot with a `WARN`;
  see [Scheduler](scheduler.md).
- Diagnostics for the whole graph (duplicate bindings, uninstantiable types, missing dependencies)
  are written to `katalyst-graph.json`.

## Production roots

The final `scanPackages(...)` call of the launch is inferred when the entry point proves it.
When it cannot (helpers, environment-dependent roots) declare it; the declaration must match
the final DSL call:

```kotlin
katalyst { scanPackages = listOf("com.example.app") }
```

An empty or omitted root list fails the build.

## Test coverage

A test plan covers the packages of the project's own classes (main and the suite). A test can
select any subset with `scan(...)`. Replace the default for fixtures that live elsewhere, or to
leave a deliberately unlinkable fixture package out:

```kotlin
katalyst { testScanPackages = listOf("com.example.app", "com.example.fixtures") }
```

A scan outside the coverage fails with a message naming the coverage.

## Packaging

- **Thin** (start scripts, `java -jar` with a `Class-Path` manifest): the application JAR is
  qualified as the last action of `jar`, against the layout of an installed distribution
  (JAR next to its dependencies by file name). Keep the manifest `Class-Path` in
  `runtimeClasspath` order. A stale or missing plan is always a boot error;
  there is no runtime-discovery fallback.
- **Fat**: Shadow archives are qualified after `shadowJar`. `relocate(...)`, `minimize()` or any
  transform that changes the linked classes fails the task. Other single-archive tasks are
  declared with `katalyst { fatArchive(tasks.named<Jar>("fatJar")) }`. A fat archive needs
  `Multi-Release: true` if a dependency is multi-release, and no `Class-Path` attribute.
- **`run`** keeps its classpath, which must equal the linked layout; entries added by other
  plugins are rejected with their paths. It must launch on the toolchain the plan was linked for.

## Compact object headers

On a Java 25 or newer toolchain, the plugin enables HotSpot compact object headers for Gradle
`run` and the installed start scripts. Opt out with
`katalyst { compactObjectHeaders.set(false) }`. JVM cache training uses the same header setting
as the installed scripts. Keep the JVM options consistent between training and deployment.
When launching a JAR directly, supply `-XX:+UseCompactObjectHeaders` yourself to enable it.

## Native access

On the same toolchains, `run` and the installed start scripts also pass
`--enable-native-access=ALL-UNNAMED`. The terminal libraries under the TUI inspector load native
code, and Java 24 and newer print a `WARNING: A restricted method ... has been called` block at
startup for every caller that has not been granted native access. Opt out with
`katalyst { enableNativeAccess.set(false) }`. When launching a JAR directly, pass the flag yourself
or add `Enable-Native-Access: ALL-UNNAMED` to the JAR manifest.

## HotSpot AOT cache

On JDK 25, enable the JVM AOT cache for the default installed application.

```kotlin
katalyst {
    aotCache {
        enabled.set(true)
    }
}
```

Run `./gradlew trainKatalystAotCache` with the environment of an isolated training deployment.
The task runs the qualified application through its runtime-ready hooks and requests normal
shutdown. HotSpot records startup classes and method profiles and assembles `app.aot` via
`-XX:AOTCacheOutput`. Training runs only when you request the task. Use `trainingEnvironment`,
`trainingArgs`, or `trainingJvmArgs` to supply overrides. The `timeoutSeconds` setting defaults
to 120 seconds and covers startup, shutdown, and cache assembly.

Deploy the trained installation with `aot-cache/app.aot`. The scripts resolve the cache under
`APP_HOME`, load it with `-XX:AOTMode=auto`, and continue to accept `JAVA_OPTS`. The app boots
normally when the cache is absent or HotSpot rejects it. Retrain when the JDK build, VM options,
ordered classpath, or artifacts change. A moved installation can boot without its cache if
HotSpot rejects the recorded classpath. Use `-Xlog:aot=info` to confirm the cache loaded and
`Using AOT-linked classes: true` appears. The cache is a launch optimization. Katalyst still
validates the linked boot plan against the launcher Java feature and classpath.

Train a qualified Shadow or other fat JAR separately with
`java -XX:+UseCompactObjectHeaders -XX:AOTCacheOutput=/path/to/app.aot -jar app.jar`.
Stop the process normally after runtime readiness. Launch with
`java -XX:+UseCompactObjectHeaders -XX:AOTMode=auto -XX:AOTCache=/path/to/app.aot -jar app.jar`
using the same JDK and VM configuration.

## Several launches

```kotlin
katalyst {
    launches {
        register("worker") {
            mainClass = "com.example.WorkerKt"
            scanPackages = listOf("com.example.worker")
        }
    }
}
```

Each launch gets `katalystAotWorker` (own plan and graph export), `runWorker` and `workerJar`.
A classpath carrying more than one launch plan is rejected. Packaging a launch elsewhere
selects its plan explicitly through the `katalystAotWorker` task output.

## Limits

Optional-module companions are detected from artifacts that exist when the dependency graph is
calculated (published jars), not from project jars built in the same invocation.
