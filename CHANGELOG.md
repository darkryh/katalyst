# Changelog

Notable changes to Katalyst. Releases before 1.0.0-beta09 are described on the [GitHub releases page](https://github.com/darkryh/katalyst/releases).

## Unreleased

### Fixed

- Netty now tracks admitted calls until the response write finishes or the shutdown grace period expires. In RC1 the handler could return before the I/O thread completed the response.

## 1.0.0-RC1

### Validation and known limitations

- The Gradle latency report separates unsent load, HTTP errors and transport failures for warm-up and measurement. Each still fails verification.
- The [traffic matrix](harness/native-benchmark/rc1.md) covers immediate, gradual, random, sustained, extended-write and burst/recovery traffic. The JVM can miss scheduled requests at cold start. A previous JVM write stall under application load remains unexplained. Native image support is experimental.

### Added

- Katalyst now bounds managed JDBC transactions by the connection pool size. The default [JDBC worker limit](docs/reference/configuration.md#database-keys) follows the available CPUs and pool size. Existing positive `database.jdbcParallelism` overrides still apply.

- [Automatic retry timing, retry windows and optional per-record serialization](docs/reference/transactions.md#retrypolicy). Configure a default with `database { retryPolicy = ... }`. Recompile consumers because the public configuration constructors and generated copy methods changed.

- Automatic BOM import for the application and library plugins. Use `dependencyManagement { enabled.set(false) }` in `katalyst` to manage versions yourself. Standalone AOT continues to use explicit platforms.
- `katalystDoctor` checks the toolchain and resolved Katalyst versions. Native applications can train or import PGO profiles, verify the optimized executable and enforce an HTTP p99 budget.

- [Experimental GraalVM native images](docs/how-to/build-native-image.md) for CIO, Netty and Jetty. Set `katalyst { native { enabled.set(true) } }` in an application project and run `nativeCompile` to build an executable with the same application code.
- [Reflection rules for native images](docs/how-to/use-libraries-in-native-images.md) in `katalyst { native { reflection { } } }`. Describe how a library uses your classes, and the build registers every function, constructor and field it needs. Includes tested recipes for Koog, Jackson, Gson, SnakeYAML, Thymeleaf, Firebase, MaxMind and others.
- `ImageIO`, `BufferedImage` and `Graphics2D` work in native images on Linux without metadata of your own. Text needs fontconfig, FreeType and a font on the machine.

### Breaking changes

- The RC1 candidate targets Kotlin 2.5 language and API levels. Upgrade the Kotlin Gradle plugin in custom builds and share convention plugins at the root with `apply false`. The application and library plugins supply Kotlin 2.5.0.

- Removed public classes that nothing in Katalyst used any more. Applications do not need them, because generated code resolves and passes the parameters:
  - `io.github.darkryh.katalyst.di.invocation.CallableInvoker`
  - `io.github.darkryh.katalyst.di.invocation.ParameterResolver`
  - `io.github.darkryh.katalyst.di.infra.KatalystModuleParametersInjector`. It also filled the parameters of modules listed in `ktor.application.modules`. Katalyst applications never load that list, but a plain Ktor application with Katalyst on its class path did.
- The boot plan format changed. Rebuild the application after upgrading. An old plan fails at startup with a message that says so.

### Changed

- Routes, tables, scheduler methods and injectable properties are now called directly by generated code, like constructors already were. Reflection is used only for members that are private in the JVM.

### Fixed

- Startup with `createMissing` no longer slows down with the number of tables. Since beta09 it asked the database about the indexes and constraints of each table separately, about 500 queries for 100 tables. PostgreSQL, MySQL and MariaDB now need 6 for any number of tables in one schema.
- `createMissing` on PostgreSQL recognises a unique index that has `INCLUDE` columns instead of adding a second constraint.
- `createMissing` on PostgreSQL recognises an existing partitioned table. Before, it ran the statements for a new table again, which could add a duplicate index.
- `createMissing` on MySQL and MariaDB no longer takes an index on the first characters of a column for an index on the whole column.
- `createMissing` compares the schema and the columns that a foreign key refers to. Before, a key to another schema or column hid a missing one. The next start can add the missing key, which needs data that satisfies it.
- A value class component whose constructor has default arguments no longer fails the build. The same holds for a value class used as configuration.
- Events published by before-commit handlers are no longer lost. They are validated and delivered like other events, in order. A chain can be 100 levels deep. A nested event with no handler now rolls the transaction back, as it already did for events published in the transaction body.
- Events are no longer lost when a transaction adapter or side effect publishes them before commit, when a side effect runs next to unrelated events, or when the deduplication store fails for one event after commit.
- Before-commit event handlers and side effects honor `timeoutMs`. The default is `0` for no limit. A timeout fails the handler or side-effect attempt.
- With `failOnHandlerError = false`, a failed before-commit handler or side effect rolls back its own writes and drops the events it queued. The remaining work can commit.

## 1.0.0-beta10

Fixes required YAML placeholders that could not be set from the command line.

### Fixed

- A required `${NAME}` placeholder whose variable is not set now takes its value from `-P:key=value`, `-Dktor.*` or Ktor options such as `-port`. Before, startup failed before those values were read, so `port: ${PORT}` could not be launched with `-port=8080`. Ktor's `$NAME` references in packaged files work the same way, and an external file can replace them too.
- A required placeholder that nothing replaces still fails startup, naming the variable, the key and the file.

### Added

- Custom `ProfileAwareConfigLoader` implementations can receive launch values through `layeredConfig(baseName, launchValues)` and `LaunchValue`. Existing loaders keep working without changes.

## 1.0.0-beta09

Fixes for the problems found in an audit of beta08, plus application readiness. Every fix ships with a test that failed before it. Database tests now run on PostgreSQL, MySQL and MariaDB in CI, and fail instead of skipping when a database is missing.

### Breaking changes

- **`externalOverrides` is removed.** Use `layeredConfig(baseName)` on `ProfileAwareConfigLoader`, which applies the same layers DI and the engine use: packaged YAML, then the external directory (`KATALYST_CONFIG_DIR` / `-Dkatalyst.config.dir`), then `-P:` options. `applicationConfigOf(map)` builds an `ApplicationConfig` from a map for tests.
- **Referenced tables are no longer created silently.** `ensureSchema` and `createMissing` used to create a table just because a managed table had a foreign key to it. Now startup fails and names the table: create it with a migration, mark it as a `SchemaTable`, or pass it to `ensureSchema` too. Schema validation reports the same case as an unresolved reference.
- `withCommandLineOptions` is marked `@KatalystInternalApi` and is no longer part of the public API.

### Added

- **Readiness.** `ApplicationReadiness` reports `STARTING`, `READY` or `STOPPING`, plus the result of every `ReadinessCheck` component. `katalystReadiness(path = "/readiness")` serves it as JSON: 200 when ready, 503 otherwise, never cached. Each check is bounded by `readiness.check-timeout-ms` (default 1000). During shutdown, readiness turns `STOPPING` before Netty, Jetty or CIO stop accepting requests. See `docs/how-to/configure-readiness.md`.
- `KatalystMigration.migrationContext()` gives a migration the database the runner opened it on.

### Fixed

**Schema**
- `ensureSchema` and `createMissing` add missing foreign keys and CHECK constraints to existing tables, and a retry after a failed run restores the indexes, unique constraints, foreign keys and CHECKs that run left out.
- PostgreSQL identifiers keep their exact case: a quoted `"Code"` column is no longer satisfied by `code`. Names longer than 63 bytes match the name PostgreSQL actually stored.
- Column lookups escape `_` and `%`, so `user_x` is no longer matched by `userAx`.
- Drift detection compares primary keys in column order, compares CHECK and partial-index predicates on PostgreSQL, finds sequences that no column owns, and continues a converted key from its current maximum. It also warns when a changed primary key is referenced by a foreign key.
- Schema work fails fast when it is given a transaction that is finished or belongs to another database.
- Schema operations read the catalog fresh. Exposed caches table names per database. A later transaction could see a dropped table as present or miss a new one. On a database without a connection pool, it failed with "connection has been closed".

**Transactions**
- `SqlExecutor` and `DatabaseTransactionManager` join an ambient transaction only when it belongs to their own database, instead of running SQL on another database's connection.
- A failing `ReadyHook` now fails startup, instead of being logged and ignored.

**Configuration**
- A `-P:key=value` option reaches application config, not only the engine.
- `${NAME}` without a default is required again: startup fails naming the variable, the key and the file, never the value.
- Placeholders read the JVM property with the exact name before the environment variable.
- Ktor `$VAR` references in packaged files work, and so does `application.yaml` in the working directory.
- A blank `-Dkatalyst.profile=` falls back to `KATALYST_PROFILE`.
- `-port=0` binds any free port instead of failing validation.
- The packaged, external and command-line layers resolve once, in the same order, for DI and for the engine. See the precedence table in `docs/reference/configuration.md`.

**Build and tooling**
- Routes declared through functions with default arguments (`$default` bridges) are found by the build-time plan.
- The IntelliJ plugin no longer counts a `SchemaTable` that is not an Exposed object as used code, matching the build-time plan, which rejects it.
- A linked run accepts extra resource-only directories on its classpath and names any extra entry that carries classes or Katalyst metadata. Shadow is 9.2.1.
