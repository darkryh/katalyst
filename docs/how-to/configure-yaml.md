# Configure your application with YAML

Katalyst loads infrastructure and runtime settings from YAML. This guide shows how to set
up the configuration source, use profiles, interpolate environment variables, and supply the
keys Katalyst recognizes. For typed config objects injected into your components, see
[Add typed service configuration](add-service-config.md).

## Install the YAML source

Katalyst does not install a configuration source from the classpath automatically. Call
`enableYamlConfiguration()` once in your bootstrap:

```kotlin
fun main(args: Array<String>) = katalystApplication(args) {
    engine(NettyServer)
    beanEngine(KoinBeanEngine)
    features {
        enableYamlConfiguration()       // installs the YAML source
        enableServerTuning()
    }
    database { fromConfiguration() }    // reads database.* from it
    scanPackages("com.example")
}
```

Place `application.yaml` under `src/main/resources`.

## Supply the database keys

`database { fromConfiguration() }` reads the `database.*` tree before dependency injection
starts. Required keys are `database.url`, `database.driver`, and `database.username`.

```yaml
database:
  url: ${DB_URL:jdbc:postgresql://localhost:5432/postgres}
  username: ${DB_USERNAME:postgres}
  password: ${DB_PASSWORD:}
  driver: ${DB_DRIVER:org.postgresql.Driver}
  pool:
    maxSize: ${DB_MAX_POOL:10}
    minIdle: ${DB_MIN_IDLE:1}
    connectionTimeout: ${DB_TIMEOUT:30000}
    idleTimeout: ${DB_IDLE_TIMEOUT:600000}
    maxLifetime: ${DB_MAX_LIFETIME:1800000}
```

Pool keys are optional; Katalyst applies HikariCP-oriented defaults for any you omit. You
can override individual pool values in code, which is useful when one value must be computed:

```kotlin
database {
    fromConfiguration()
    maxPoolSize = 20
    minIdleConnections = 4
}
```

The full key list is in the [configuration reference](../reference/configuration.md#database-keys).

## Interpolate environment variables

Any value may reference an environment variable with `${VAR:default}`. The variable wins
when set; otherwise the default after the colon is used. An empty default (`${DB_PASSWORD:}`)
resolves to an empty string. A whole-value `${VAR}` or packaged `$VAR` with no default is required.
When the variable is unset, a higher YAML layer or a launch override for the key can supply the
value. Otherwise startup fails and names the variable, key and file.
See [configuration precedence](../reference/configuration.md#precedence-for-the-application-and-the-server).

```yaml
jwt:
  secret: ${JWT_SECRET:local-secret-for-development-only}
  issuer: ${JWT_ISSUER:katalyst-example}
```

Keep secrets out of source control: commit safe defaults and inject real values through the
environment in deployed environments.

## Use profiles

Set the `KATALYST_PROFILE` environment variable to layer a profile file on top of the base
`application.yaml`. With `KATALYST_PROFILE=prod`, Katalyst loads `application.yaml` first,
then `application-prod.yaml`, with the profile overriding matching keys.

```bash
export KATALYST_PROFILE=prod
java -jar app.jar
```

Typical layout:

```
src/main/resources/
├── application.yaml          # shared defaults
├── application-dev.yaml      # local development overrides
├── application-staging.yaml
└── application-prod.yaml     # production overrides (mostly ${ENV} references)
```

## The server deployment block

Every application needs a `ktor.deployment` block: the engine reads it on every boot, and
startup stops with the name of any required key that is missing. These are all the required
keys:

```yaml
ktor:
  deployment:
    host: ${SERVER_HOST:0.0.0.0}
    port: ${SERVER_PORT:8080}
    shutdownGracePeriod: ${SHUTDOWN_GRACE_PERIOD:1000}    # ms
    shutdownTimeout: ${SHUTDOWN_TIMEOUT:5000}             # ms
    connectionGroupSize: ${CONNECTION_GROUP_SIZE:8}
    workerGroupSize: ${WORKER_GROUP_SIZE:8}
    callGroupSize: ${CALL_GROUP_SIZE:8}
    maxInitialLineLength: ${MAX_INITIAL_LINE_LENGTH:4096} # bytes
    maxHeaderSize: ${MAX_HEADER_SIZE:8192}                # bytes
    maxChunkSize: ${MAX_CHUNK_SIZE:8192}                  # bytes
    connectionIdleTimeoutMs: ${CONNECTION_IDLE_TIMEOUT:180000}
```

`features { enableServerTuning() }` additionally makes these settings available to engine
modules as a bean. See the [server deployment keys](../reference/configuration.md#server-deployment-keys)
for the optional ones, including TLS.

## Read config values directly

Any component can receive the `ConfigProvider` by constructor parameter and read arbitrary
keys:

```kotlin
class JwtSettingsService(config: ConfigProvider) : Service {
    private val secret = config.getString("jwt.secret")
    private val issuer = config.getString("jwt.issuer")
    init { require(secret.isNotBlank()) { "jwt.secret must not be blank" } }
}
```

For anything beyond a handful of ad-hoc reads, prefer a typed config object — see
[Add typed service configuration](add-service-config.md).

## Related

- [Configuration reference](../reference/configuration.md) — every key and helper.
- [Add typed service configuration](add-service-config.md) — `ConfigBinder`, `@ConfigPrefix`,
  and `ConfigBinding`.
- [Choose a server engine](choose-an-engine.md) — how the deployment block maps to engines.

