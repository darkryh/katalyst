# Testing

Katalyst ships two testing modules that boot the same dependency-injection graph your
application uses, so tests exercise real wiring. For a walkthrough, see
[Test your application](../how-to/test-applications.md).

| Module | Provides |
|--------|----------|
| `katalyst-testing-core` | `katalystTest`, `katalystTestEnvironment`, `KatalystTestEnvironment.runTest`, `KatalystTestEnvironment.concurrently`, `inMemoryDatabaseConfig`, `FakeConfigProvider` |
| `katalyst-testing-ktor` | `katalystTestApplication` |

## katalystTest and KatalystTestEnvironment.runTest

Use these helpers for suspending integration tests in place of hand-written `runTest`
wrappers. Both return `Unit` and run the block on `Dispatchers.Default` with a real-time
timeout of 60 seconds by default. `katalystTest` creates an environment and closes it when
the block succeeds, fails, or times out. If you already own an environment, call `env.runTest`
and close it separately. The timeout covers the suspending block.

```kotlin
fun katalystTest(
    configure: KatalystTestEnvironmentBuilder.() -> Unit,
    timeout: Duration = 60.seconds,
    block: suspend KatalystTestEnvironment.() -> Unit,
): Unit

fun KatalystTestEnvironment.runTest(
    timeout: Duration = 60.seconds,
    block: suspend KatalystTestEnvironment.() -> Unit,
): Unit
```

```kotlin
@Test
fun `lists bookmarks in a fresh environment`() = katalystTest({ scan("com.example") }) {
    assertTrue(get<BookmarkService>().list().isEmpty())
}

@Test
fun `lists bookmarks in the fixture environment`() = env.runTest(timeout = 15.seconds) {
    assertTrue(get<BookmarkService>().list().isEmpty())
}
```

## KatalystTestEnvironment.concurrently

`concurrently` runs `times` calls on a dedicated pool of `times` threads, releases them
from a shared start gate, and closes the pool afterward. It returns one `Result` per call
in index order and requires `times > 0`.

```kotlin
suspend fun <T> KatalystTestEnvironment.concurrently(
    times: Int,
    block: suspend (index: Int) -> T,
): List<Result<T>>
```

```kotlin
@Test
fun `reads from two callers`() = katalystTest({ scan("com.example") }) {
    val service = get<BookmarkService>()
    val results = concurrently(times = 2) { service.list() }
    assertTrue(results.all { it.getOrThrow().isEmpty() })
}
```

The helpers are in `io.github.darkryh.katalyst.testing.core`.

## katalystTestEnvironment

Boots the full container against a database and returns a `KatalystTestEnvironment`.

```kotlin
fun katalystTestEnvironment(
    block: KatalystTestEnvironmentBuilder.() -> Unit
): KatalystTestEnvironment
```

The builder accepts:

| Method | Purpose |
|--------|---------|
| `database(config: DatabaseConfig)` | Set the database (use `inMemoryDatabaseConfig()` for H2). |
| `databaseConfig(config)` | Alias for `database`. |
| `scan(vararg packages: String)` | Packages to discover. |
| `scan(packages: Iterable<String>)` | Same, from an iterable. |
| `overrideModules(...)` | Replace bindings with test doubles. |

```kotlin
val env = katalystTestEnvironment {
    database(inMemoryDatabaseConfig())
    scan("com.example")
}
```

### Test plans

A test environment boots on a *test plan* that the build links for the test task's own classpath.
By default, the Gradle plugin covers packages in the project's own classes and in Gradle project
dependencies on the suite's runtime classpath. Each `scan(...)` selects from that coverage using
varargs, an `Iterable`, or spreads. Omit `scan(...)` for an environment that discovers nothing.
A scan outside the coverage fails with the linked packages and the Gradle project where you can
update them. See [Test coverage](gradle-plugin.md#test-coverage).

Inside this repository, the `io.github.darkryh.katalyst.conventions.test-plans` convention
links plans for the modules' own `Test` tasks with `KatalystAotCli`.

`KatalystTestEnvironment`:

| Member | Purpose |
|--------|---------|
| `get<T>()` | Resolve a bean by type. |
| `database` | Get the environment-owned Exposed `Database` for `transaction(env.database) { … }`. |
| `close()` | Tear down the container (call in `@AfterTest`). |

Use `env.get<SqlExecutor>()` for raw SQL. See [Reaching the database in tests](../how-to/test-applications.md#reaching-the-database-in-tests).

`close()` closes every `AutoCloseable` bean in the container, override modules included — the same
contract production has (see [Bean lifecycle at shutdown](di-auto-wiring.md#bean-lifecycle-at-shutdown)).
A client shared across tests must therefore not be registered in an environment: build it per
environment, or register a wrapper that is not `AutoCloseable`.

The environment installs the same optional features as production — `ConfigProvider`, events,
migrations, scheduler, and WebSockets when on the classpath — so `requireScheduler()`,
`EventBus`, and `DatabaseTransactionManager` behave identically.

## katalystTestApplication

Wraps Ktor's `testApplication` and installs every auto-discovered route, middleware, and
WebSocket route before requests run. The trailing lambda is a Ktor test scope (`client` is
available) and receives the environment.

```kotlin
@Test
fun `creates a bookmark`() = katalystTestApplication(
    configureEnvironment = {
        database(inMemoryDatabaseConfig())
        scan("com.example")
    }
) { env ->
    val response = client.post("/bookmarks") {
        contentType(ContentType.Application.Json)
        setBody("""{"url":"https://kotlinlang.org"}""")
    }
    assertEquals(HttpStatusCode.Created, response.status)
    assertEquals(1, env.get<BookmarkService>().list().size)
}
```

For WebSocket tests, install the Ktor `WebSockets` client plugin and reuse `client`.

## inMemoryDatabaseConfig

Returns a `DatabaseConfig` for an embedded H2 in-memory database — fast and isolated per test.

```kotlin
fun inMemoryDatabaseConfig(): DatabaseConfig
```

For real-database tests, build a `DatabaseConfig` pointing at a Testcontainers Postgres
instance and pass it to `database(...)` instead.

## FakeConfigProvider

A `ConfigProvider` backed by an in-memory map, for unit tests that need config values without
a container.

```kotlin
val config = FakeConfigProvider(mapOf(
    "jwt.secret" to "test-secret",
    "jwt.issuer" to "test"
))
val settings = JwtSettingsService(config)
```

It implements the full `ConfigProvider` surface (`getString`, `getInt`, `getLong`,
`getBoolean`, `getList`, `getAllKeys`) plus typed `get`/`getOrNull`/`getAll`.

## Coverage

Kover is applied at the root. Generate an HTML report per module:

```bash
./gradlew :module:koverHtmlReport
# build/reports/kover/html/index.html
```

## See also

- [Test your application](../how-to/test-applications.md)
- [DI & auto-wiring](di-auto-wiring.md) — what the test container wires.



## Running Katalyst's database tests

The repository tests PostgreSQL 16, MySQL 8.4, and MariaDB 11. Use JDK 25 and run the database
test modules from the repository root.

```bash
export KATALYST_TEST_REQUIRE_DATABASES=true
./gradlew :katalyst-di:test :katalyst-testing-core:test :katalyst-persistence:test \
  :katalyst-migrations:test :katalyst-transactions:test
```

Docker users can run this command as shown. The test fixture starts a matching Testcontainers
image when an external URL is absent. To use existing servers, set the URL and credentials for
each engine you want to supply.

| Server | URL variable | Credential variables |
| --- | --- | --- |
| PostgreSQL | `KATALYST_TEST_POSTGRES_URL` | `KATALYST_TEST_POSTGRES_USER`, `KATALYST_TEST_POSTGRES_PASSWORD` |
| MySQL | `KATALYST_TEST_MYSQL_URL` | `KATALYST_TEST_MYSQL_USER`, `KATALYST_TEST_MYSQL_PASSWORD` |
| MariaDB | `KATALYST_TEST_MARIADB_URL` | `KATALYST_TEST_MARIADB_USER`, `KATALYST_TEST_MARIADB_PASSWORD` |

Use disposable development credentials. Include a database path in each JDBC URL, for example
`jdbc:postgresql://127.0.0.1:5432/verify`. PostgreSQL tests create and drop isolated schemas,
need `TEMP` for CHECK probes, and use `CREATEDB` and `CREATEROLE` for the resilience and CHECK
permission tests. MySQL and MariaDB tests create and drop isolated databases, so their users
need the corresponding privileges. The fixture cleans up the namespaces it creates.

With neither an external URL nor Docker, JUnit skips the affected tests with a message naming
the missing configuration. `KATALYST_TEST_REQUIRE_DATABASES=true` turns those skips into
failures. A supplied database that cannot be reached also fails the test. The CI and release
verification gates run in required mode against three health-checked services shared by their
test tasks. The `database-test-support` project supplies fixtures to repository and sample tests
through test dependencies and is unpublished.
