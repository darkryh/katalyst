# Build a native image

Native support is **experimental** in 1.0.0-RC1. Use the Katalyst plugin and libraries
from the same build. Keep your existing `main`, engine and bindings. JVM builds need
no extra plugin or GraalVM installation.

## Build and run

Use JDK 25 for Gradle. Set `GRAALVM_HOME` to an Oracle GraalVM 25 installation with
`native-image`. The harnesses used 25.0.4. Enable native builds in the application module.

```kotlin
katalyst {
    native {
        enabled.set(true)
        // Optional compiler flags shared by the main and PGO builds
        buildArgs.add("--exact-reachability-metadata")
    }
}
```

The application plugin supplies the tested Native Build Tools version. No GraalVM installation
is needed for JVM tasks. Run `./gradlew katalystDoctor` to check the local installation.
Standalone AOT users supply `id("org.graalvm.buildtools.native") version "1.1.21"` themselves.
Projects that already apply the official plugin can keep using its DSL.

Keep the dependencies you need on `runtimeClasspath`. Exclusions also apply to the
image. With `katalyst-starter-observability`, include `google()` in your repositories.

```sh
./gradlew nativeCompile
```

Run the executable in the application module's `build/native/nativeCompile/` directory
with your usual environment variables and arguments. It needs no application JARs.
Katalyst verifies the boot plan and generates reachability metadata during the build.

Allow several GB of RAM for compilation. On macOS arm64, one build used 6.4 GB and
the larger coverage application used up to 9 GB. A large backend with many libraries
needed more than 8 GB on Linux. If the build runs out of memory:

- Build on a machine with 16 GB, and set the limit with `NATIVE_IMAGE_OPTIONS=-J-Xmx12g`.
- A memory-constrained Linux build used
  `NATIVE_IMAGE_OPTIONS="-J-Xmx8g -J-XX:MaxNewSize=600m -J-XX:NewSize=600m -J-XX:+UseCompactObjectHeaders --parallelism=6"`.
  Allow for memory outside the heap too.
- Exclude libraries you never call from `runtimeClasspath` and `nativeImageClasspath`.
  The native plugin puts both on the image and Katalyst checks that they match, so
  use the same exclusions and versions for both. Excluding from only one does not work.

## Tested combinations

| [Engine](choose-an-engine.md) | Databases | Notes |
| --- | --- | --- |
| CIO | PostgreSQL, MySQL, MariaDB, in-memory H2 | HTTP/1.1 only. CIO has no HTTPS or HTTP/2 server support. Use a proxy for HTTPS. |
| Netty | PostgreSQL, MySQL, MariaDB | HTTP/2, TLS and optional epoll (Linux) and kqueue (macOS) transports. |
| Jetty | PostgreSQL, MySQL, MariaDB | Ordinary image, including HTTP/2 and TLS. |

All three engines ran the full feature checks on macOS arm64, including WebSockets,
JWT with remote keys and PostgreSQL with SCRAM over TLS. H2 ran in the CIO smoke test.
Linux arm64 testing covered Netty with PostgreSQL and MySQL. Other combinations
and Windows were not tested.

## When to add metadata

Katalyst scans the linked classpath for Kotlin `@Serializable` types, Exposed column
types and DAO entities, and Netty channel handlers. For libraries that use reflection
on your classes, such as Jackson, Gson or Koog, add
[reflection rules](use-libraries-in-native-images.md). Supply your own metadata for
PostgreSQL arrays with more than three dimensions and
driver classes registered with `addDataType` or `datatype.*`. Put it in
`src/main/resources/META-INF/native-image/<group>/<artifact>/reachability-metadata.json`.

When Logback is present, Katalyst registers its SLF4J provider, configurators and
the components named in the packaged `logback-test.xml` or `logback.xml`.
For a console appender with `<withJansi>true</withJansi>` or a variable in
that setting, Katalyst also registers Jansi's `out()` and `err()` methods
when Jansi is on the runtime classpath.

Native boot permits both `slf4j-nop` and an empty provider list. If SLF4J
falls back to a no-op logger because a listed provider cannot load, boot
fails with the service configuration error. Check that provider’s service
file and constructor metadata.

Variables in values still work. Class names and include paths computed at run
time need their own metadata. An ordinary image can load `-Dlogback.configurationFile=other.xml`
using classes named in the packaged file. Logback reports and skips unknown classes.
Strict images can stop while looking up the external path. Janino-based `<if>`
conditions were not tested.

## Locales and strict builds

The PostgreSQL driver formats a number while connecting. If the host locale is
missing from the image, an ordinary build falls back to neutral formatting. A strict
image can stop during the connection. Include the languages you deploy with, for
example Spanish and German.

```kotlin
graalvmNative {
    binaries.named("main") {
        buildArgs.add("-H:IncludeLocales=es,de")
    }
}
```

To check registrations, add `buildArgs.add("--exact-reachability-metadata")` in the
same block, rebuild and run the executable with `-XX:MissingRegistrationReportingMode=Exit`.
Exercise the routes and startup options you use.

On GraalVM 25.0.4, strict builds reject some shared metadata. The Netty and CIO
coverage builds exclude `net.java.dev.jna:jna` and `com.google.protobuf:protobuf-java` through
`graalvmNative.metadataRepository.excludedModules`. Jetty needs shared metadata
that fails this check, so use an ordinary image and test its features directly.
The runtime flag alone can miss unregistered lookups in an ordinary image.

The strict CIO coverage image built with H2 on its classpath. Only the strict Netty
coverage build excluded H2 after a compiler error in `MathUtils.generateAlternativeSeed`.

Two limits also apply on the JVM. DAO entity classes cannot be private, and
Katalyst's WebSocket options lack the content converter required by `sendSerialized`.

## Train and verify an application with PGO

Use a GraalVM distribution with profile-guided optimization (PGO). Train each deployed
application with a representative mix of requests, data sizes and background work.
Keep a separate acceptance workload to catch regressions on less common paths.
Use isolated test services and disposable data. Both processes inherit the Gradle
environment, so exclude production credentials and use a separate test configuration.

The following example assumes your application reads SERVER_HOST and SERVER_PORT,
serves /ready and /items, and provides two scripts. Each command receives
`KATALYST_BASE_URL` and must exit with a nonzero status on failure. The scripts can
exercise writes, authenticated flows, queues or additional latency targets.

```kotlin
katalyst {
    native {
        enabled.set(true)
        pgo {
            training {
                readinessUrl.set("http://127.0.0.1:8901/ready")
                environment.put("SERVER_HOST", "127.0.0.1")
                environment.put("SERVER_PORT", "8901")
                args.add("-Xmx960m")
                command.set(listOf("python3", "perf/train.py", "--mix", "weekday"))
                timeoutSeconds.set(600)
            }
            verification {
                readinessUrl.set("http://127.0.0.1:8902/ready")
                environment.put("SERVER_HOST", "127.0.0.1")
                environment.put("SERVER_PORT", "8902")
                args.add("-Xmx960m")
                command.set(listOf("python3", "perf/acceptance.py"))
                latency {
                    path.set("/items?limit=20")
                    requestsPerSecond.set(300)
                    warmupSeconds.set(10)
                    durationSeconds.set(60)
                    concurrency.set(64)
                    requestTimeoutSeconds.set(5)
                    maxP99Millis.set(75)
                }
            }
        }
    }
}
```

Run `./gradlew nativeVerify` to run the entire chain. Ordinary `nativeCompile`
remains independent. Run the individual tasks to inspect intermediate results.

| Task | Result |
|---|---|
| nativeInstrumentedCompile | Builds an instrumented image with the main classpath and Katalyst metadata checks. |
| nativeTrain | Runs the training workload, stops the app and collects a fresh `build/native/katalyst/training/application.iprof`. |
| nativeProfiles | Checks the profile structure and stages only the selected files. GraalVM handles compatibility during compilation. |
| nativeOptimizedCompile | Builds the optimized binary under `build/native/nativeOptimizedCompile/` at level 3 using the staged profiles. |
| nativeVerify | Starts that binary and runs the verification workload. |

Training and verification always rerun when selected. For repeatable comparisons,
copy a successful training profile outside `build/`, omit the training block and
use `profiles.from("perf/reads.iprof", "perf/writes.iprof")` inside `pgo`.
You can also combine imported profiles with a fresh training run. Keep profiles
private and record the application revision, GraalVM version, target and traffic
mix. Retrain after significant changes. Structural checks cannot prove that a
profile matches the application or represents real traffic.

To compare collectors on supported targets, set
`garbageCollector.set(io.github.darkryh.katalyst.gradle.NativeGarbageCollector.G1)`
or choose `SERIAL`. The default inherits the main image choice. Use
`buildArgs.addAll("-J-Xmx6g", "--parallelism=3")` for compiler limits. Leave
optimization, PGO and collector flags under a single owner.

### Interpret the latency report

Each workload needs a loopback HTTP readiness endpoint with an explicit free port
and at least one of `command` and `latency`. The command runs first. Use
`workingDirectory`, `commandEnvironment`, `startupSeconds` and `shutdownSeconds`
to customize launch and cleanup. For HTTP GET traffic, `headers` supplies request
headers. A non-2xx response, timeout or exhausted concurrency limit fails the run.

Read `build/reports/katalyst/nativeVerify.json` after verification. For a latency
run the p99 is the time by which 99% of measured requests completed, rounded up
to the next sample rank. Timing starts at the scheduled send time and includes
client delays. The rate is offered traffic. Only successful measured requests
contribute to percentiles. They are null when none succeed. The `warmup` and
`measurement` objects each record `scheduled`, `unsent` (the outstanding limit
was full), `httpErrors` (non-2xx responses) and `clientErrors` (failed exchanges).
Any miss or error fails verification. The probe finishes the affected phase
to count failures and skips measurement if warm-up failed. Use at least 100
measured requests and preferably many thousands. The optional threshold is an
application objective. Instrumentation adds overhead, so use the optimized
executable for decisions. Repeat at the same offered load, CPU and heap limits.
Check errors, throughput, memory and p99 together. Use an independent load
generator for production capacity planning.

For a runnable example, publish the matching library version locally, then run
`./gradlew -p harness/native-smoke -PsmokePgo nativeVerify` with Python 3 installed.
It uses in-memory H2 and loopback port 18099.
