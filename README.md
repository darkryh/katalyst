# Katalyst

> A convention-driven backend framework for Kotlin and Ktor — Spring Boot's developer
> experience, the Kotlin way.

[![Maven Central](https://img.shields.io/maven-central/v/io.github.darkryh.katalyst/katalyst-core?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.darkryh.katalyst/katalyst-core)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.5.0-blue.svg?logo=kotlin)](https://kotlinlang.org)
[![Ktor](https://img.shields.io/badge/Ktor-3.6.2-orange.svg?logo=ktor)](https://ktor.io)

Katalyst gives a Ktor service the things you would otherwise wire by hand: dependency
injection, YAML configuration, Exposed + HikariCP persistence, transactions, database
migrations, a scheduler, an in-process event bus, WebSockets, and testing helpers. You
declare a component by implementing an interface and point Katalyst at your package — its
Gradle plugin finds, validates, and orders everything at build time, and the app boots from
that plan. No annotations, no module files, no classpath scanning at startup.

- 🚀 **Start a project:** scaffold a ready-to-run app with the
  **[project generator](https://darkryh.github.io/katalyst/new/)** — name it, pick what it
  should do, and download a Gradle project. No setup required.
- 📖 **Read the docs:** the [documentation site](https://darkryh.github.io/katalyst/), also
  browsable as Markdown under [`docs/`](docs/index.md).

## Why Katalyst

If you have written Spring Boot, this will feel familiar — autowiring, a starter stack,
sensible defaults — but it stays idiomatic Kotlin and runs on Ktor:

- **Interface-driven discovery, not annotations.** Implement `Service`, `Component`,
  `CrudRepository`, `EventHandler`, or return the right type from a function, and the build
  finds it. Constructor parameters are injected by type.
- **Explicit, readable bootstrap.** One `katalystApplication { … }` block declares your
  engine, DI adapter, config source, database, scanned packages, schema policy, and
  feature toggles. Nothing is hidden.
- **Fail-fast, mostly at build time.** Missing dependencies and circular graphs fail the
  build; invalid config and checksum drift surface during boot with actionable diagnostics —
  not at the first request.

## Installation

Requires JDK 25+, Kotlin 2.5.x, and Ktor 3.6.x. The fastest start is the
[project generator](https://darkryh.github.io/katalyst/new/); to wire it up by hand, use the
current version shown on the Maven Central badge above:

```kotlin
// settings.gradle.kts
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()        // serves the Katalyst Gradle plugin
    }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()              // androidx.compose transitives of the observability starter
    }
}
```

```kotlin
// build.gradle.kts
plugins {
    // Applies Kotlin JVM, serialization and application, and links the boot plan at build time.
    id("io.github.darkryh.katalyst") version "1.0.0-beta06" // latest version — see the badge above
}

application { mainClass = "com.example.ApplicationKt" }

dependencies {
    implementation(platform("io.github.darkryh.katalyst:katalyst-bom:1.0.0-beta06"))

    implementation("io.github.darkryh.katalyst:katalyst-starter-web")
    implementation("io.github.darkryh.katalyst:katalyst-starter-engine-netty") // pick one engine starter
    implementation("io.github.darkryh.katalyst:katalyst-starter-persistence")

    // Add only the optional features the application uses.
    implementation("io.github.darkryh.katalyst:katalyst-starter-migrations")
    implementation("io.github.darkryh.katalyst:katalyst-starter-scheduler")
    implementation("io.github.darkryh.katalyst:katalyst-starter-websockets")

    testImplementation("io.github.darkryh.katalyst:katalyst-starter-test")
}
```

The plugin also pins the JDK 25 toolchain and links a separate plan for each test task
(see the [Gradle plugin reference](docs/reference/gradle-plugin.md)). Feature starters are
opt-in: migrations, scheduler, and WebSockets are pulled in only when you list them. See the [module map](docs/reference/modules.md) for every artifact, including
the Jetty and CIO engines.

## Quick start

Declare the whole application in one block:

```kotlin
import io.github.darkryh.katalyst.di.katalystApplication
import io.github.darkryh.katalyst.config.yaml.enableYamlConfiguration
import io.github.darkryh.katalyst.koin.KoinBeanEngine
import io.github.darkryh.katalyst.ktor.engine.netty.NettyServer

fun main(args: Array<String>) = katalystApplication(args) {
    engine(NettyServer)                          // pick a server engine
    beanEngine(KoinBeanEngine)                    // pick a DI adapter
    features {
        enableYamlConfiguration()                // install the YAML source (before database)
    }
    database { fromConfiguration() }              // read database.* from it
    scanPackages("com.example")                   // the build links everything here
    schema { validateOnStartup() }                // schema policy
}
```

Declare a service — implementing `Service` is the only signal needed:

```kotlin
class GreetingService(private val repository: GreetingRepository) : Service {
    suspend fun greet(name: String): String = transactionManager.transaction {
        repository.recordGreeting(name)
        "Hello, $name"
    }
}
```

And a route — `katalystRouting` registers it automatically:

```kotlin
fun Route.greetingRoutes() = katalystRouting {
    get("/greet/{name}") {
        val service = call.ktInject<GreetingService>()
        call.respond(service.greet(call.parameters["name"]!!))
    }
}
```

Run it:

```bash
./gradlew run
# Katalyst bootstrap → server running on http://0.0.0.0:8080
```

Full walkthrough: the [getting-started tutorial](docs/getting-started.md).

## IDE support

Katalyst discovers entry points by convention, so IntelliJ IDEA and Android Studio can't
tell they're used and flag them as unused. Install the **Katalyst Support** plugin — from
**Settings → Plugins → Marketplace**, or the
[JetBrains Marketplace](https://plugins.jetbrains.com/plugin/32380-katalyst-support) — and
the editor treats routes, services, repositories, event handlers, and scheduled jobs as live
code, with no `@Suppress("unused")` needed. See
[Install the IDE plugin](docs/how-to/install-ide-plugin.md) for the full feature list.

## Documentation

The docs follow the [Diátaxis](https://diataxis.fr) model — four sections, each for a
different need:

- **[Tutorial](docs/getting-started.md)** — learn by building your first service.
- **[How-to guides](docs/how-to/index.md)** — recipes for configuration, persistence,
  migrations, scheduling, events, WebSockets, engines, and testing.
- **[Reference](docs/reference/index.md)** — every module, the application DSL, discovery
  interfaces, config keys, and each subsystem.
- **[Explanation](docs/explanation/index.md)** — the bootstrap lifecycle and design
  rationale.

## Examples

- [`samples/katalyst-example`](samples/katalyst-example) — full stack (auth, persistence,
  events, scheduler, WebSockets, migrations) on the Netty engine with profile-aware YAML.

## Building and testing

```bash
./gradlew build                                    # compile all modules + run checks
./gradlew :katalyst-scheduler:test                 # test a single module
cd samples && ./gradlew :katalyst-example:koverHtmlReport  # sample coverage report
```

See the [contributing guidelines](AGENTS.md) for repository conventions.

## License

<!-- TODO: confirm and link the project's LICENSE file. -->
