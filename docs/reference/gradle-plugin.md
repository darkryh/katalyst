# Gradle plugin

The plugin links the boot plan at build time. Apply it once, in the module that holds the
application (or, in library mode, in a module that only tests Katalyst code).

```kotlin
plugins { id("io.github.darkryh.katalyst") }   // Kotlin JVM, serialization, application, linking
```

`id("io.github.darkryh.katalyst.aot")` applies only the linking to a build that already has
the plugins it needs.

## Dependency management

Starting with the 1.0.0-RC1 candidate, apply the application or library plugin once per module.
Use Kotlin 2.5 and JDK 25. In multi-project builds declare shared convention plugins at the root
with `apply false` so subprojects share a Kotlin plugin classloader.

The plugin imports the matching `katalyst-bom` as a regular Gradle platform on
`implementation` for applications and `api` for Java libraries. Standard test configurations
inherit it. The platform supplies constraints for Katalyst modules, selected Ktor, Koin,
Exposed, coroutines and serialization artifacts, HikariCP, Logback, SLF4J and the H2,
PostgreSQL, MySQL and MariaDB JDBC drivers. Constraints alone add no runtime classes.
Gradle can select a different version when other requirements participate. Inspect the
result with `dependencyInsight --configuration runtimeClasspath --dependency postgresql`.

Builds using their own platform can set `katalyst { dependencyManagement { enabled.set(false) } }`
or use `-Pkatalyst.manageDependencies=false`. The DSL takes precedence. Standalone
`io.github.darkryh.katalyst.aot` leaves version management entirely to the build.

```kotlin
dependencies {
    // Standalone AOT or manual alignment only
    implementation(platform("io.github.darkryh.katalyst:katalyst-bom:1.0.0-RC1"))
    implementation("io.github.darkryh.katalyst:katalyst-starter-web")
}
```

Run `./gradlew katalystDoctor` in application or library projects to resolve the runtime
artifacts, inspect the selected Java toolchain and check for framework version drift.
When Native Build Tools is applied the task probes `native-image --version` using
`GRAALVM_HOME`, then `JAVA_HOME`, then PATH. This checks the local installation.
A custom GraalVM launcher can differ. Use `nativeVerify` for actual PGO and binary checks.

## What it wires

| Mode | Trigger | Result |
|---|---|---|
| Application | `application` plugin | `katalystAot` links the launch of `application.mainClass`. Its output is a task-built directory on `main.output`, so `jar`, `run`, `installDist`/`distZip` and any packager that takes the output see the plan. |
| Library | `io.github.darkryh.katalyst.library`, or a JVM library with the AOT plugin | Test plans and plans for opted-in tool launches. |
| Tests | every `Test` task, both modes | `katalystAot<Task>` (`katalystAotTest`, `katalystAotIntegrationTest`, ...) links that task's effective classpath, including test-only dependencies and optional-module companions found on it. The plan is first on the task's classpath. |

## Multi-module builds

- Use `io.github.darkryh.katalyst` in an application module. It applies Kotlin JVM,
  Kotlin serialization and `application`, pins the Java 25 toolchain and links production
  and test plans.
- Use `io.github.darkryh.katalyst.library` in a library module that tests Katalyst code.
  It applies Kotlin JVM, Kotlin serialization and `java-library`, pins the Java 25 toolchain
  and links test plans.
- Use `io.github.darkryh.katalyst.aot` when a convention plugin already configures the JVM
  plugins and toolchain. The standalone artifact leaves Kotlin Gradle plugin selection to that
  build. It links production plans when `application` is present and test plans for every `Test` task.

If you use the umbrella ID in a library module, apply `java-library` first. The umbrella
checks for it during plugin application and otherwise applies `application`.

For a precompiled convention plugin, add the standalone AOT artifact to the build-logic
dependencies. Set `katalystVersion` to the Katalyst release used by the rest of the build.

```kotlin
// build-logic/build.gradle.kts
plugins { `kotlin-dsl` }

repositories {
    gradlePluginPortal()
    mavenCentral()
}

val katalystVersion = providers.gradleProperty("katalystVersion").get()
dependencies {
    implementation("io.github.darkryh.katalyst:katalyst-aot-gradle-plugin:$katalystVersion")
}
```

```kotlin
// build-logic/src/main/kotlin/my-katalyst-library.gradle.kts
plugins {
    id("my-jvm-library") // Your existing JVM convention
    id("io.github.darkryh.katalyst.aot")
}
```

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

A test plan covers packages from the project's own classes (main and the suite) and from Gradle
project dependencies on that suite's runtime classpath. A test can select any subset with
`scan(...)`. Set `testScanPackages` to replace the default coverage, for example to include an
external library's fixtures or to exclude a package:

```kotlin
katalyst { testScanPackages = listOf("com.example.app", "com.example.fixtures") }
```

A scan outside the coverage reports the missing roots, the linked coverage and the Gradle
project where you can update it.

### Testing against an application module

Add `testImplementation(project(":app"))` to a test module that applies the AOT plugin.
Gradle selects the application's unlinked runtime JAR for the test suite. The suite's plan
covers the application's packages, so its tests can call `scan("com.example.app")` with the
default settings.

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
  For direct launches, you can put resource-only directories before or after the JAR on the
  classpath. They must contain no `.class` files or entries under `META-INF/katalyst/`.
  On Unix, for example, use `java -cp config:app-all.jar com.example.MainKt` to load an
  external `application.yaml` ahead of the bundled one. To keep secrets out of the classpath
  entirely, prefer `KATALYST_CONFIG_DIR`; see
  [Profiles and external YAML](configuration.md#profiles-and-external-yaml).
- **`run`** keeps every linked classpath entry in its original order. You can add resource-only
  directories anywhere with `tasks.named<JavaExec>("run") { classpath += files("config-local") }`.
  Absent directories are skipped. Missing JAR entries fail the task. Existing extras must
  contain no `.class` files or `META-INF/katalyst`
  metadata. Use the filesystem configuration directory (`katalyst.config.dir` or
  `KATALYST_CONFIG_DIR`) to load local secrets. The JVM must match the toolchain the plan was
  linked for.

The `-XX:+UseCompactObjectHeaders` and `--enable-native-access=ALL-UNNAMED` options added
by `run` and the installed start scripts are optional for direct JAR launches.

## Compact object headers

On a Java 25 or newer toolchain, the plugin enables HotSpot compact object headers for Gradle
`run` and the installed start scripts. Opt out with
`katalyst { compactObjectHeaders.set(false) }`. JVM cache training uses the same header setting
as the installed scripts. Keep the JVM options consistent between training and deployment.
When launching a JAR directly, supply `-XX:+UseCompactObjectHeaders` yourself to enable it.

## Native image reflection

`katalyst { native { reflection { } } }` describes how libraries use classes by reflection. It applies only with the
`org.graalvm.buildtools.native` plugin. `katalystNative` writes the metadata and
`build/reports/katalyst/native-reflection.txt`. See
[Use libraries in a native image](../how-to/use-libraries-in-native-images.md).

| Call | Registers |
| --- | --- |
| `models(classes) { fields() }` | Constructors, getters, setters and record components of the selected types and every type they reach. `fields()` adds instance fields. |
| `callable(functions)` | Functions, their default arguments and annotations. Parameter and result types as in `models`. |
| `constructors(classes)` | Declared constructors only. |
| `fields(fields)` | The selected fields only. |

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

Use `launches` to add a production entry point to an application module.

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

Use `link(...)` for a tool or seeder that boots with `katalystTestEnvironment`. It works in
application and library modules and links a test-style plan from the JavaExec task's classpath.
Register the task and call `link` during build script evaluation. Use a test source set's
runtime classpath directly to select the unlinked variant of any application dependencies.
After linking, the JavaExec task accepts the same extra resource directories as `run`.

```kotlin
val seed by tasks.registering(JavaExec::class) {
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "com.example.SeedKt"
}
katalyst { link(seed) }
```

## Limits

Optional-module companions are detected from artifacts that exist when the dependency graph is
calculated (published jars), not from project jars built in the same invocation.

### Profile-guided native builds

Applications with the GraalVM Native Build Tools plugin can opt into
`katalyst { native { pgo { } } }`. Configure `training` or supply `profiles` for
`nativeOptimizedCompile`. Add `verification` to enable `nativeVerify`. See
[Train and verify an application with PGO](../how-to/build-native-image.md#train-and-verify-an-application-with-pgo).
