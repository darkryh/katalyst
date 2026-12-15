# How-to guides

How-to guides are recipes. Each one solves a single real task and assumes you already know
the basics (if you don't, start with the [tutorial](../getting-started.md)). For the full
option set behind any task, follow the links into the [reference](../reference/index.md).

## Upgrades

- [Migrate to Katalyst beta07](migrate-to-beta07.md) — upgrade from beta05 or beta06.

## Configuration

- [Configure your application with YAML](configure-yaml.md) — profiles, environment
  variables, database keys, server deployment.
- [Add typed service configuration](add-service-config.md) — load and inject your own
  config objects with `ConfigBinder`, `@ConfigPrefix`, and `ConfigBinding`.

## Persistence

- [Define tables and repositories](define-tables-and-repositories.md) — map entities, add
  custom queries, run managed raw SQL.
- [Run database migrations](run-migrations.md) — write migrations, control startup
  execution, check status and dry-runs.

## Application features

- [Schedule background jobs](schedule-jobs.md) — cron, fixed-delay, fixed-rate, and
  one-time jobs.
- [Publish and handle events](publish-and-handle-events.md) — domain events, handlers, and
  transaction-aware publishing.
- [Add routes, middleware, and exception handlers](add-routes-and-middleware.md) — the Ktor
  DSLs Katalyst installs for you.
- [Add WebSockets](add-websockets.md) — real-time endpoints with auto-discovery.

## Runtime

- [Configure application readiness](configure-readiness.md) — route traffic based on boot state and app checks.
- [Choose a server engine](choose-an-engine.md) — Netty, Jetty, or CIO.
- [Build a native image](build-native-image.md) — experimental GraalVM support.
- [Use libraries in a native image](use-libraries-in-native-images.md) — reflection rules and tested recipes.
- [Test your application](test-applications.md) — unit, integration, and end-to-end tests.

## Tooling

- [Install the IDE plugin](install-ide-plugin.md) — teach IntelliJ IDEA and Android Studio
  Katalyst's conventions so entrypoints aren't flagged unused (no `@Suppress` needed).

