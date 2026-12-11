# Katalyst

> A convention-driven backend framework for Kotlin and Ktor — Spring Boot's developer
> experience, the Kotlin way.

[![Maven Central](https://img.shields.io/maven-central/v/io.github.darkryh.katalyst/katalyst-core?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.darkryh.katalyst/katalyst-core)
[![CI](https://github.com/darkryh/katalyst/actions/workflows/ci.yml/badge.svg?branch=master)](https://github.com/darkryh/katalyst/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

Katalyst gives a Ktor service what you would otherwise wire by hand: dependency injection,
YAML configuration, a database with transactions and migrations, scheduled jobs, events,
WebSockets, a live terminal inspector, and testing helpers. Implement an interface, and
Katalyst wires it in — no annotations, no module files.

## Start a project

The **[project generator](https://darkryh.github.io/katalyst/new/)** builds a ready-to-run
Gradle project: name it, pick what it should do, and download it.

<a href="https://darkryh.github.io/katalyst/new/">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/generator-dark.svg">
    <img alt="Name your service, pick what it does, run it" src="docs/assets/generator-light.svg" width="900">
  </picture>
</a>

## Quick start

Declare the whole application in one block:

```kotlin
fun main(args: Array<String>) = katalystApplication(args) {
    engine(NettyServer)                          // pick a server engine
    beanEngine(KoinBeanEngine)                    // pick a DI adapter
    features { enableYamlConfiguration() }        // read application.yaml
    database { fromConfiguration() }              // connect using its database settings
    scanPackages("com.example")                   // where your code lives
}
```

Declare a service — implementing `Service` is all it takes:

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
        val service by call.ktInject<GreetingService>()
        call.respond(service.greet(call.parameters["name"]!!))
    }
}
```

Run it with `./gradlew run`. The [getting-started tutorial](docs/getting-started.md) walks
through it step by step.

## IDE support

Install the **Katalyst Support** plugin from
[JetBrains Marketplace](https://plugins.jetbrains.com/plugin/32380-katalyst-support) (or
**Settings → Plugins → Marketplace** in IntelliJ IDEA and Android Studio). Your routes,
services, repositories, event handlers and scheduled jobs then stop showing up as unused code.
See [Install the IDE plugin](docs/how-to/install-ide-plugin.md).

## Documentation

The [documentation site](https://darkryh.github.io/katalyst/) (also under [`docs/`](docs/index.md)):

- **[Tutorial](docs/getting-started.md)** — build your first service.
- **[How-to guides](docs/how-to/index.md)** — configuration, persistence, migrations,
  scheduling, events, WebSockets, engines and testing.
- **[Reference](docs/reference/index.md)** — every module, the application DSL and the
  configuration keys.
- **[Explanation](docs/explanation/index.md)** — how Katalyst boots, and why it is designed
  this way.

A complete example app lives in [`samples/katalyst-example`](samples/katalyst-example).

## Contributing

Run `./gradlew build` to compile and test everything. See the
[contributing guidelines](AGENTS.md) for repository conventions and the
[database test matrix](docs/reference/testing.md#running-katalysts-database-tests)
for local PostgreSQL, MySQL, and MariaDB setup.

## License

Katalyst is released under the [Apache License 2.0](LICENSE).
