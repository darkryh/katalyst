# Configuration

Katalyst's configuration system loads settings from YAML, validates them in code, and injects
strongly typed values without hand-written wiring. The Gradle plugin's build-time linker finds
the typed config classes; boot binds them from the plan without scanning the classpath. This page
documents the `ConfigProvider` interface, the typed configuration binding patterns, the
`ConfigProvider` read extensions, and every recognized key.

For task-oriented help, see [Configure with YAML](../how-to/configure-yaml.md) and
[Add typed service configuration](../how-to/add-service-config.md).

## Gradle application roots

Use `katalyst { scanPackages = listOf(...) }` in the application's Gradle build to declare the
production roots when the application DSL calculates them dynamically. The declared set must
match the final [application DSL roots](application-dsl.md#scanpackages). Link each launch that
uses a different set with its own declaration.

## ConfigProvider

The runtime configuration tree. Inject it into any component to read keys directly.

```kotlin
class JwtSettingsService(config: ConfigProvider) : Service {
    private val secret = config.getString("jwt.secret")
}
```

| Method | Returns |
|--------|---------|
| `getString(key, default = "")` | `String` |
| `getInt(key, default = 0)` | `Int` |
| `getLong(key, default = 0L)` | `Long` |
| `getBoolean(key, default = false)` | `Boolean` |
| `getList(key, default = emptyList())` | `List<String>` |
| `getAllKeys()` | `Set<String>` — every known key |

Keys are dotted paths into the YAML tree (`jwt.secret`, `database.pool.maxSize`). For
anything beyond a few ad-hoc reads, prefer a typed config class (below) or the read extensions.

## Typed configuration binding

`katalyst-config-provider` supports two binding styles for typed config classes. The build-time
linker records both in the boot plan; at boot, generated binders read the keys. They are **not**
alternatives to the application DSL's `database { … }` block — that block still owns
infrastructure config needed before DI starts.

### Choosing a pattern

- Need the config **before DI can start** (database, server port)? Use the application DSL's
  `database { … }` block. Typed config classes are not bound yet at that point.
- Need the config **injected into a component** (API keys, feature flags, messaging
  endpoints)? Use `@ConfigPrefix`/`@ConfigKey`, or `ConfigBinding` for imperative logic.

| | Annotation-driven (`@ConfigPrefix`) | Code escape hatch (`ConfigBinding`) |
|---|---|---|
| Discovery | `@ConfigPrefix`-annotated class | `ConfigBinding` implementor |
| Binding | Each primary-constructor property reads a derived key (`prefix.kebab-case(name)`), or an explicit `@ConfigKey` override | Imperative — the constructor reads whatever it needs from the injected `ConfigProvider` |
| Constructor shape | One parameter per bound property (`String`, `Int`, `Long`, `Boolean`) | Single `ConfigProvider` parameter |
| Validation | `init { require(...) }` on the data class | Whatever the constructor body does |
| Use case | Straightforward key-per-property config | Derived defaults, cross-key validation, or custom parsing |

Both styles are discovered by the build-time linker, bound by generated binders at boot, and
registered as a singleton in the container — inject the
config type as a constructor parameter like any other dependency.

### Annotation-driven: @ConfigPrefix / @ConfigKey

```kotlin
@ConfigPrefix("notification")
data class NotificationApiConfig(
    val baseUrl: String,
    val apiKey: String,
    @ConfigKey("notification.timeout-seconds") val timeoutSeconds: Int = 30
) {
    init {
        require(baseUrl.isNotBlank()) { "notification.base-url is required" }
    }
}
```

Each property binds to `notification.<kebab-case(property)>` (`baseUrl` becomes
`notification.base-url`) unless overridden with `@ConfigKey` on that parameter. A missing
required key, or a failed `init` `require`, throws `ConfigException` and fails bootstrap.

### Code escape hatch: ConfigBinding

```kotlin
class SmtpConfig(provider: ConfigProvider) : ConfigBinding {
    val host: String = provider.requiredString("smtp.host")
    val port: Int = provider.intOrNull("smtp.port") ?: 25
}
```

Implementors must declare a primary constructor taking a single `ConfigProvider` parameter.
Use this when keys map to values through logic a declarative annotation cannot express.

Full walkthrough: [Add typed service configuration](../how-to/add-service-config.md).

## ConfigProvider read extensions

`katalyst-config-provider` supplies nullable-first Kotlin extensions on `ConfigProvider` —
used by the generated binders and available for imperative reads (for example, inside a
`ConfigBinding`):

```kotlin
provider.requiredString("notification.baseUrl")   // throws ConfigException if missing/blank
provider.requiredInt("notification.port")
provider.requiredLong("notification.windowMs")
provider.requiredBoolean("notification.strict")

provider.stringOrNull("notification.region")       // null if missing; throws if present but malformed
provider.intOrNull("notification.timeoutSeconds")
provider.longOrNull("notification.windowMs")
provider.booleanOrNull("notification.enabled")
```

`requiredX` fails fast with a `ConfigException` naming the key when it is missing (or blank,
for strings) or malformed. `xOrNull` returns `null` when the key is absent, but still throws
when the key is present with a malformed value — combine it with `?:` to supply a default.

## Profiles and external YAML

Set `KATALYST_PROFILE` or the JVM system property `katalyst.profile` to select a profile such as
`local` or `prod`. Set `KATALYST_CONFIG_DIR` or `katalyst.config.dir` to load YAML from one external
directory. For both settings, a non-blank system property wins over the environment variable, and
blank values are treated as unset: `-Dkatalyst.profile=` selects no profile of its own and
`KATALYST_PROFILE` then applies. Relative paths resolve against the JVM working
directory. Set these bootstrap values at launch, before the YAML provider is constructed.

| Precedence | Location | File |
|------------|----------|------|
| 1 (lowest) | Classpath | `application.yaml` |
| 2 | Classpath | `application-<profile>.yaml` |
| 3 | External directory | `application.yaml` |
| 4 (highest) | External directory | `application-<profile>.yaml` |

Later files override matching keys. Nested maps merge recursively, and lists and scalars replace
earlier values. Profile files are searched when a profile is active. Both locations use UTF-8
and accept an optional byte order mark (BOM). Use `${VAR:default}` to read an environment variable
or fall back to the default after the colon. Startup logs name the directory and files loaded from
it. Configuration diagnostics identify external files as `file:/absolute/path/application.yaml`.

Startup fails if the configured path is missing or is a regular file. The error names the path
and the system property or environment variable that selected it. Individual files are optional.
Empty files and files containing only whitespace or comments contribute no settings.
An active profile requires at least one non-empty profile file across the two locations. The error
names the profile and, when configured, the external directory that was searched. Invalid YAML or
invalid UTF-8 fails startup with the classpath resource name or the absolute file path. The error
gives the line and column and the kind of problem but never quotes the file, because a
configuration file can hold secrets. A document is limited to 3 MiB; larger files are rejected
without being read in full.

### Precedence for the application and the server

The application's `ConfigProvider` (and so `@ConfigPrefix` binding, generated binders and telemetry) and the
Ktor engine read the same YAML files with the same profile (including files in the working directory), the
same merge of the packaged and external files, and the same placeholder rules. `${VAR}` placeholders are
expanded once after the merge:

- `${VAR:default}` uses the variable when set and the default otherwise. For `${NAME}` the lookup is a JVM
  system property named exactly `NAME` first, then the environment variable named exactly `NAME`. Nothing
  is translated: `-Dapp.secret=x` does not feed `${APP_SECRET}` and does not override the key `app.secret`.
- An empty placeholder (`${VAR:}`, `$VAR:`) means unset for application configuration: the key is absent, so
  Kotlin defaults apply (`Int`, `Duration`, `String` with a default) and `String?` is null. The engine keeps
  the empty string as Ktor did; it only reads `ktor.*` keys. A literal `""` in YAML is a value.
- A whole-value `${VAR}` or packaged Ktor `$VAR` reference with no default is required. A higher YAML
  file can replace the key before the requirement is checked. If the merged value still needs an
  unset variable, the highest launch override for that exact key supplies the value verbatim. If
  there is no replacement, startup fails and names the variable, configuration key and file.
  Diagnostics record the source of a replacement, such as `command-line:-P`, without its value.

One precedence table covers both, from lowest to highest:

| Precedence | Source | Application config | Server |
|------------|--------|--------------------|--------|
| 1 (lowest) | Packaged YAML, or `application*.yaml` in the working directory when the classpath has none and no external directory is configured | yes | yes |
| 2 | External directory YAML (`$KATALYST_CONFIG_DIR/application.yaml`, then `application-<profile>.yaml`) | yes | yes |
| 3 | JVM system properties starting with `ktor.` (`-Dktor.deployment.port=9000`) | only for unsatisfied required placeholders | yes |
| 4 | Real `-P:key=value` command-line options (`-P:app.greeting=cli=value`), values kept exactly | yes | yes |
| 5 (highest) | Ktor's own options (`-port`, `-host`, `-sslPort`, `-sslKeyStore`, `-path`, `-watch`) | only for unsatisfied required placeholders | yes |

`-P:` options reach `getString`, `getInt`, typed binding and telemetry (which attributes the key to
`command-line:-P`) once the provider is installed through `enableYamlConfiguration()` or
`configuration(source)`. A raw `YamlConfigurationSource()` sees launch arguments during the
`katalystApplication` block only when they satisfy a missing required placeholder. A standalone
source still knows about JVM `ktor.*` properties. A set variable or inline default resolves as
usual in the YAML source, even when a server option changes the value the engine uses. For example,
with `-port=0`, the raw provider returns `0` for `port: "${PORT}"` when `PORT` is unset, and
returns `8080` for `port: "${PORT:8080}"`.

Values in packaged YAML (and a working-directory file) also keep Ktor's own reference syntax:
`port: $PORT`, `port: "$PORT:8080"`, `$?NAME` (optional), `$$` (a literal `$`) and a reference to
another key such as `$ktor.deployment.port`. A JVM system property is read before the environment
variable, as in Ktor. Values from the external directory are not interpreted this way: a value that
starts with `$` there is kept as written.

Lists and maps follow the YAML rules above: a list in a higher file replaces the whole list,
including `[]`. A launch override can satisfy a required list element by replacing the whole list
with comma-separated values or by supplying its exact index, such as `-P:app.tags.0=first`.
Keys and values written in YAML keep their `=`, spaces and newlines.

An explicit `-config=<file>` option replaces the YAML layers for the server: Katalyst adds no
packaged or external layer to Ktor, which applies its usual defaults, such as host `0.0.0.0`. The same
holds when no config loader supplies a layered configuration. Only
the exact `-config=` option counts; `-configExtra=x` is an ordinary argument. The application's
`ConfigProvider` still reads the YAML layers for application settings.

`ktor.deployment.host`, `ktor.deployment.port` and `ktor.deployment.sslPort` in the application's
deployment configuration are always the connectors the engine binds, including values that come
from `-port`, `-host` or a JVM property.

For local secrets, add `config-local/` to `.gitignore` and put overrides in
`config-local/application-local.yaml`. Run from the project directory.

```bash
KATALYST_PROFILE=local KATALYST_CONFIG_DIR=config-local ./gradlew run
```

Use the same setting with installed scripts or set `Environment=KATALYST_CONFIG_DIR=/etc/myapp`
in a systemd service. For an executable JAR, pass the property before `-jar`.

```bash
java -Dkatalyst.config.dir=/etc/myapp -jar app-all.jar
```

For a container, mount the directory read-only and pass its path inside the container.

```bash
docker run --rm -p 8080:8080 \
  --mount "type=bind,source=$PWD/config-prod,target=/etc/myapp,readonly" \
  -e KATALYST_CONFIG_DIR=/etc/myapp -e KATALYST_PROFILE=prod myapp:latest
```

## Custom providers

Implement `ConfigProvider` (for example, backed by Consul or a secrets manager) and register
it through a configuration feature:

```kotlin
katalystApplication(args) {
    feature(YamlConfigurationFeature(myProvider))
    // …
}
```

Katalyst does not install a configuration source from the classpath automatically — you must
call `enableYamlConfiguration()` or register a source.

## Database keys

Read by `database { fromConfiguration() }`. Required: `database.url`, `database.driver`,
`database.username`.

| Key | Type | Notes |
|-----|------|-------|
| `database.url` | string | JDBC URL. **Required.** |
| `database.driver` | string | JDBC driver class. **Required.** |
| `database.username` | string | **Required.** |
| `database.password` | string | Optional. |
| `database.pool.maxSize` | int | Hikari max pool size. |
| `database.pool.minIdle` | int | Hikari minimum idle connections. |
| `database.pool.connectionTimeout` | long (ms) | |
| `database.pool.idleTimeout` | long (ms) | |
| `database.pool.maxLifetime` | long (ms) | |
| `database.pool.poolName` | string | Names the Hikari pool (default: `katalyst-pool`). |
| `database.pool.leakDetectionThreshold` | long (ms) | Logs suspected connection leaks after this interval (default: 0, off). |
| `database.pool.keepaliveTime` | long (ms) | Checks idle connections at this interval (default: 0, off). |
| `database.pool.validationTimeout` | long (ms) | Bounds connection validation (default: the lesser of 5000 ms and the connection timeout). |
| `database.autoCommit` | boolean | |
| `database.transactionIsolation` | string | JDBC isolation level name. |
| `database.jdbcParallelism` | int | Optional positive cap on concurrent JDBC dispatcher tasks. See below for the default. |

Omitted pool keys fall back to HikariCP-oriented defaults. Override individual values in code
through the `database { … }` block.

Katalyst shares a JDBC executor across the managers it creates for one database
at startup. A managed root transaction waits for a pool permit before opening
its JDBC transaction. If the pool is busy, the coroutine suspends without
blocking a worker. Transaction telemetry reports `WAITING_FOR_PERMIT` while a
root is queued here. Hikari's pending counter only includes calls inside Hikari.
Joined calls reuse the root connection. A suspended root
keeps its permit while it owns the connection. Rollback callbacks, after-commit
handlers and retry delays run after the permit is released.

The default worker limit is `max(2, min(availableProcessors + 1, pool.maxSize))`.
One extra worker lets a blocking driver call overlap other work. The limit applies to runnable JDBC work. A transaction suspended on another
operation frees the worker. Set `database.jdbcParallelism` only when measurements
justify an override. It changes neither the connection count nor the global
coroutine scheduler. Code that borrows a connection directly still competes for
the pool and may incur Hikari checkout waits.

## Server deployment keys

Read on every boot — the engine needs them — whether or not `enableServerTuning()` is set
(that toggle additionally exposes them to engine modules as a bean). All live under
`ktor.deployment`. A missing required key fails bootstrap with a `ConfigException` naming it.

| Key | Type | Notes |
|-----|------|-------|
| `host` | string | Bind address. **Required.** |
| `port` | int | HTTP port. **Required.** |
| `sslPort` | int | Optional. Set to enable HTTPS (needs `ktor.security.ssl`). |
| `shutdownGracePeriod` | long (ms) | **Required.** |
| `shutdownTimeout` | long (ms) | **Required.** |
| `shutdownUrl` | string | Optional graceful-shutdown endpoint. |
| `rootPath` | string | Context path. Optional (default: `/`). |
| `watchPaths` | list | Optional. Paths watched for development reload. |
| `connectionGroupSize` | int | Accept threads (Netty). **Required.** |
| `workerGroupSize` | int | Parsing threads (Netty). **Required.** |
| `callGroupSize` | int | Application threads (Netty). **Required.** |
| `shareWorkGroup` | boolean | Netty only. Use the same event loops for socket work and application calls. Defaults to `false`. |
| `maxInitialLineLength` | int (bytes) | **Required.** |
| `maxHeaderSize` | int (bytes) | **Required.** |
| `maxChunkSize` | int (bytes) | **Required.** |
| `connectionIdleTimeoutMs` | long (ms) | **Required.** |
| `requestTimeoutMs` | long (ms) | Optional. |
| `maxThreads` / `minThreads` | int | Optional. Jetty thread pool, must be > 0 when set; ignored by other engines. |

When several Netty instances share a core, try setting `shareWorkGroup` to `true`
under `ktor.deployment`. In the [density benchmark](https://github.com/darkryh/katalyst/blob/master/harness/native-benchmark/density.md),
ten native processes served 17% more requests in total. A single JVM had a higher p99
under maximum load. Check tail latency with your own traffic, especially if application
code blocks a thread.

For CIO on a similarly constrained host, test `-Dkotlinx.coroutines.io.parallelism=4`
as a JVM option or a native executable argument. In the same benchmark it raised
total throughput by 26% at ten native instances. It limits shared `Dispatchers.IO`
work across the process. Test other blocking work and bursts before adopting it.
Leave `database.jdbcParallelism` at its separate default.

TLS settings live under `ktor.security.ssl` (`keyStore`, `keyAlias`, `keyStorePassword`,
`privateKeyPassword`, `trustStore`, `trustStorePassword`, and provider/factory options).

## Readiness keys

Katalyst binds readiness options during bootstrap using its typed `@ConfigPrefix` mechanism.
The timeout applies independently to each discovered check.

| Key | Type | Notes |
|-----|------|-------|
| `readiness.check-timeout-ms` | long (ms) | Positive per-check timeout. Default is 1000 ms. A malformed or non-positive value fails bootstrap. |

```yaml
readiness:
  check-timeout-ms: ${READINESS_CHECK_TIMEOUT_MS:1000}
```

## Transaction keys

Katalyst handles [transaction retries](transactions.md#retrypolicy) automatically.
Optional Kotlin overrides in `database { }` require no YAML keys.

| Key | Type | Notes |
|-----|------|-------|
| `transaction.logging.enabled` | boolean | Logs each transaction's phases (default: `true`). |

## Telemetry and inspector flags

These are read at JVM start, not from YAML: set each as a JVM system property (`-D…`) or the
environment variable beside it. The system property wins when both are set. They apply only
when `katalyst-starter-observability` (or `katalyst-telemetry` / `katalyst-tui`) is on the
classpath.

| System property | Environment variable | Default | Effect |
|-----|-----|-----|-----|
| `katalyst.telemetry.enabled` | `KATALYST_TELEMETRY_ENABLED` | `true` | `false` turns telemetry off entirely. |
| `katalyst.telemetry.host` | `KATALYST_TELEMETRY_HOST` | `127.0.0.1` | Loopback address the transport binds; a non-loopback value is replaced with `127.0.0.1`. |
| `katalyst.telemetry.port` | `KATALYST_TELEMETRY_PORT` | `0` | Fixed transport port; `0` lets the OS pick one. |
| `katalyst.telemetry.memoryBudgetBytes` | `KATALYST_TELEMETRY_MEMORY_BUDGET_BYTES` | `12582912` (12 MB) | Reported in the telemetry snapshot; not enforced yet. |
| `katalyst.telemetry.quiet` | `KATALYST_TELEMETRY_QUIET` | `false` | `true` raises the root logger to WARN once telemetry attaches. |
| `katalyst.telemetry.shutdownControl` | `KATALYST_TELEMETRY_SHUTDOWN_CONTROL` | `true` | `false` stops the inspector's `/shutdown` from stopping the backend. |
| `katalyst.telemetry.spill` | `KATALYST_TELEMETRY_SPILL` | `false` | Read but currently has no effect. |
| `katalyst.tui.enabled` | `KATALYST_TUI_ENABLED` | `true` | `false` keeps the embedded inspector from taking over the terminal. |

## Exceptions

| Exception | Thrown when |
|-----------|-------------|
| `ConfigException` | A required key is missing/blank, or a present value is malformed. Surfaces during bootstrap. |

## See also

- [Configure with YAML](../how-to/configure-yaml.md)
- [Add typed service configuration](../how-to/add-service-config.md)
- [Application DSL](application-dsl.md) — `enableYamlConfiguration`, `database`,
  `enableServerTuning`.

