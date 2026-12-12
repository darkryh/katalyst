# Test your application

Katalyst's testing helpers boot the same DI graph your application uses, so tests exercise
real wiring — repositories, transactions, events, and the scheduler — without bespoke
bootstrappers. This guide shows how to choose and use each helper.

## Add the test dependencies

One starter covers all the testing helpers. Its version comes from the BOM you already
declare for the main dependencies, so add the BOM to the test configuration too and omit the
starter's version:

```kotlin
testImplementation(platform("io.github.darkryh.katalyst:katalyst-bom:1.0.0-beta10"))
testImplementation("io.github.darkryh.katalyst:katalyst-starter-test")
```

`katalyst-starter-test` brings the integration test helpers, `katalystTestApplication`,
JUnit 5, the Ktor WebSocket test client, and Testcontainers for PostgreSQL.

## Choose a helper

| Goal | Helper |
|------|--------|
| Unit-test a config reader or validator | `FakeConfigProvider` (no DI bootstrap) |
| Integration-test services, repositories, events, scheduler | `katalystTest` |
| Run a suspending test in an environment you already manage | `env.runTest` |
| Exercise a race between callers | `env.concurrently` |
| End-to-end test over HTTP or WebSockets | `katalystTestApplication` |
| Test against real Postgres | `katalystTest` + Testcontainers |

## Integration tests with katalystTest

Use `katalystTest` in place of a hand-written `runTest` wrapper for a suspending integration
test. It boots the container, runs the test with a real-time timeout (60 seconds by default),
and closes the environment even on failure. Resolve beans with `get<T>()` inside the block.
Use `inMemoryDatabaseConfig()` for a fast embedded H2 database.

```kotlin
import io.github.darkryh.katalyst.testing.core.inMemoryDatabaseConfig
import io.github.darkryh.katalyst.testing.core.katalystTest
import kotlin.test.Test
import kotlin.test.assertNotNull

class AuthServiceIntegrationTest {
    @Test
    fun `registers an account`() = katalystTest(
        configure = {
            database(inMemoryDatabaseConfig())
            scan("com.example")
        },
    ) {
        val service = get<AuthService>()
        val account = service.register("a@example.com", "Ada")
        assertNotNull(account.id)
    }
}
```

The environment installs the same optional features as production — `ConfigProvider`, events,
migrations, scheduler, and WebSockets (when on the classpath) — so calls like
`requireScheduler()` behave identically.

### Reaching the database in tests

Resolve `env.get<SqlExecutor>()` for raw SQL against the environment's database. Use
`env.database` to pass its Exposed handle to an explicit `transaction`. The environment
owns the pool and closes it at teardown.

```kotlin
import io.github.darkryh.katalyst.database.SqlExecutor
import io.github.darkryh.katalyst.testing.core.katalystTest
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.test.Test
import kotlin.test.assertEquals

class DatabaseIntegrationTest {
    @Test
    fun `reads a row written through Exposed`() = katalystTest(configure = {}) {
        val env = this
        transaction(env.database) {
            exec("CREATE TABLE messages (body VARCHAR(32) NOT NULL)")
            exec("INSERT INTO messages VALUES ('hello')")
        }

        val body = env.get<SqlExecutor>().queryOne("SELECT body FROM messages") { it.getString(1) }
        assertEquals("hello", body)
    }
}
```

For a standalone repository test or tool that does not boot Katalyst, open and close your
own pool with `DatabaseFactory.create(config).use { factory -> … }`. Use `factory.database`
for Exposed or `factory.createSqlExecutor()` for raw SQL. See the [persistence reference](../reference/persistence.md#databasefactory).

### Reuse an environment and start concurrent calls

If the fixture already manages a `KatalystTestEnvironment`, use `env.runTest` for the test
body. It uses the same real-time timeout and leaves teardown to the fixture. Call
`concurrently` inside the block to release workers from a shared start gate on a dedicated
thread pool. The returned `List<Result<T>>` lets you assert each caller's outcome by index.

```kotlin
import io.github.darkryh.katalyst.testing.core.concurrently
import io.github.darkryh.katalyst.testing.core.runTest
import kotlin.time.Duration.Companion.seconds

@Test
fun `registers two accounts concurrently`() = env.runTest(timeout = 20.seconds) {
    val service = get<AuthService>()
    val results = concurrently(times = 2) { index ->
        service.register("account-$index@example.com", "Account $index")
    }
    results.forEach { assertNotNull(it.getOrThrow().id) }
}
```

### Override a binding

Swap a dependency for a fake with `overrideModules`:

```kotlin
katalystTest(configure = {
    database(inMemoryDatabaseConfig())
    scan("com.example")
    overrideModules(module { single<Clock> { FixedClock() } })
}) {
    // Exercise the service with the fixed clock.
}
```

### Use Postgres via Testcontainers

Pass a `DatabaseConfig` pointing at the container instead of `inMemoryDatabaseConfig()`:

```kotlin
PostgreSQLContainer("postgres:16").use { postgres ->
    postgres.start()
    katalystTest(configure = {
        database(DatabaseConfig(
            url = postgres.jdbcUrl,
            username = postgres.username,
            password = postgres.password,
            driver = "org.postgresql.Driver",
        ))
        scan("com.example")
    }) {
        // Exercise the service against Postgres.
    }
}
```

## End-to-end tests with katalystTestApplication

`katalystTestApplication` wraps Ktor's `testApplication` and installs every auto-discovered
route, middleware, and WebSocket route before requests run. The lambda receives the test
environment so you can assert on both HTTP responses and bean state.

```kotlin
import io.github.darkryh.katalyst.testing.ktor.katalystTestApplication
import io.github.darkryh.katalyst.testing.core.inMemoryDatabaseConfig
import io.ktor.client.request.*
import io.ktor.http.*
import kotlin.test.Test
import kotlin.test.assertEquals

class ApiE2ETest {
    @Test
    fun `creates a bookmark over HTTP`() = katalystTestApplication(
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
}
```

For WebSocket tests, install the Ktor `WebSockets` client plugin and reuse the provided
`client`.

## Unit tests with FakeConfigProvider

For pure logic that only needs config values, construct a `FakeConfigProvider` with the
entries you want — no container needed:

```kotlin
val config = FakeConfigProvider(mapOf("jwt.secret" to "test-secret", "jwt.issuer" to "test"))
val settings = JwtSettingsService(config)
```

## Coverage

Kover is applied at the root. Generate an HTML report per module:

```bash
./gradlew :app:koverHtmlReport
# open build/reports/kover/html/index.html
```

## Related

- [Testing reference](../reference/testing.md) — the helper signatures and builder methods.
- [Publish and handle events](publish-and-handle-events.md) — testing event flows.
- [Schedule background jobs](schedule-jobs.md) — testing scheduled jobs.
