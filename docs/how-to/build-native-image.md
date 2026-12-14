# Build a native image

**Experimental.** Native support is unreleased. Use the Katalyst plugin and libraries
from the same build. Keep your existing `main`, engine and bindings. JVM builds need
no extra plugin or GraalVM installation.

## Build and run

Use JDK 25 for Gradle. Set `GRAALVM_HOME` to an Oracle GraalVM 25 installation with
`native-image`. The harnesses used 25.0.4. Add this line to the application module's
existing `plugins` block alongside `io.github.darkryh.katalyst`.

```kotlin
id("org.graalvm.buildtools.native") version "1.1.21"
```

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
