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
- Unsupported configuration or scheduler shapes (for example a `@ConfigPrefix` class the linker
  cannot construct, or a scheduler method the bytecode proof rejects) are build errors that name
  the class, not boot-time surprises.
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

## Application class-data sharing

On JDK 21, enable AppCDS for the default installed application with this Gradle configuration.

```kotlin
katalyst {
    appCds {
        enabled.set(true)
    }
}
```

Run `./gradlew trainKatalystAppCds` with the environment of an isolated training deployment.
Training runs the qualified application through runtime-ready hooks and then requests its normal
shutdown so HotSpot can write the archive. It runs only when you request the training task.
Use `trainingEnvironment`, `trainingArgs`, or `trainingJvmArgs` to supply overrides. The
default `timeoutSeconds` covers startup, shutdown and the archive dump.

Deploy the trained `installDist` directory with `app-cds/application.jsa`. The start scripts
resolve it relative to the installation and continue to accept `JAVA_OPTS`. They start normally if
the archive is missing or HotSpot rejects it. Train at the deployment's final installation path.
JDK 21 can reject a moved archive when the recorded absolute classpath no longer exists. Retrain
when the install location, JDK build, VM options, ordered classpath, or artifacts change.
`app-cds/application.key` records those training inputs. Use `-Xlog:cds=info,class+load=info`
to confirm the VM maps the archive and loads application classes from it.

An independently qualified fat JAR can use its own archive. Train with
`-XX:ArchiveClassesAtExit=/path/to/application.jsa` before `-jar`, wait through readiness,
and stop the application normally. For subsequent launches use
`java -Xshare:auto -XX:SharedArchiveFile=/path/to/application.jsa -jar app.jar` with the same JDK and VM options.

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
