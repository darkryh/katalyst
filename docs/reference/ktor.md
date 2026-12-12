# Ktor integration

The `katalyst-ktor` module provides the DSLs Katalyst installs automatically once dependency
injection is ready: routing, middleware, WebSockets, and exception handlers. Each is an
extension function you place under a scanned package. Inside any of them, `ktInject` resolves
dependencies. For task help, see [Add routes, middleware, and exception handlers](../how-to/add-routes-and-middleware.md)
and [Add WebSockets](../how-to/add-websockets.md).

Katalyst discovers and invokes these functions, so your code never calls them; the
[IDE plugin](../how-to/install-ide-plugin.md) marks them as used so they aren't reported unused.

## katalystRouting

Registers routes. Available on both `Route` and `Application`.

```kotlin
fun Route.katalystRouting(block: Route.() -> Unit)
fun Application.katalystRouting(block: Routing.() -> Unit)
```

```kotlin
fun Route.authRoutes() = katalystRouting {
    route("/api/auth") {
        post("/login") {
            val service by call.ktInject<AuthenticationService>()
            call.respond(service.login(call.receive()))
        }
    }
}
```

A route function may also declare injected parameters, supplied when Katalyst invokes it:

```kotlin
fun Route.authRoutes(service: AuthenticationService) = katalystRouting {
    post("/login") { call.respond(service.login(call.receive())) }
}
```

## katalystReadiness

Installs an opt-in GET route at the supplied path, relative to the current `Route`. A top-level
route extension that calls this DSL is discovered under `scanPackages`, just like other routes.

```kotlin
fun Route.katalystReadiness(path: String = "/readiness")
```

Requests that reach the route receive `application/json` and `Cache-Control: no-store`.
A successful probe returns 200 and `{"ready":true,"state":"READY","failures":[]}`.
An unsuccessful probe returns 503. For example, a check failure after successful startup
could return the following body.

```json
{
  "ready": false,
  "state": "READY",
  "failures": [
    { "check": "com.example.DatabaseReadiness", "reason": "Timed out after 1000 ms" }
  ]
}
```

| Lifecycle state | Meaning |
|---|---|
| `STARTING` | Bootstrap is in progress. Readiness waits for migrations, schema policy, startup hooks, the listening server, and successful completion of ready hooks. |
| `READY` | Bootstrap completed. Each probe runs the application's checks concurrently. If any check fails, the report's `ready` field is false while the lifecycle stays `READY`. |
| `STOPPING` | Shutdown has begun. New probes skip dependency checks, and a probe already evaluating checks cannot report a successful result once it observes shutdown. |

A standalone bootstrap without an HTTP engine, including the default test environment, can
become ready after runtime-ready hooks finish. Application code can inject `ApplicationReadiness`
from `io.github.darkryh.katalyst.core.lifecycle` and call `check()` for the same report.

See [Configure application readiness](../how-to/configure-readiness.md) for authentication,
Kubernetes, and load balancer setup.

## katalystMiddleware

Installs Ktor plugins and applies cross-cutting setup. Defined on `Application`.

```kotlin
fun Application.katalystMiddleware(block: MiddlewareBuilder.() -> Unit)
```

```kotlin
fun Application.security() = katalystMiddleware {
    val jwtSettings by ktInject<JwtSettingsService>()
    jwtSettings.configure(this@security)
}
```

For programmatic middleware, the module also exposes the `Middleware` interface and
`MiddlewareResult`.

## katalystWebSockets

Registers WebSocket routes. Defined on `Route`. Requires `features { enableWebSockets() }`.

```kotlin
fun Route.katalystWebSockets(block: Route.() -> Unit)
```

```kotlin
fun Route.notificationRoutes() = katalystWebSockets {
    webSocket("/ws/users") {
        send(Frame.Text("""{"type":"welcome"}"""))
        for (frame in incoming) { /* … */ }
    }
}
```

### WebSocket options

Configure the plugin in the bootstrap with `enableWebSockets { … }`, which builds a
`WebSocketOptions`:

| Field | Meaning |
|-------|---------|
| `pingPeriod` | Interval between ping frames. |
| `timeout` | Connection inactivity timeout. |
| `maxFrameSize` | Maximum frame size in bytes. |
| `masking` | Whether outgoing frames are masked. |

## katalystExceptionHandler

Registers typed exception handlers. Defined on `Application`.

```kotlin
fun Application.katalystExceptionHandler(block: ExceptionHandlerBuilder.() -> Unit)
```

```kotlin
fun Application.exceptionHandlers() = katalystExceptionHandler {
    exception<ValidationException> { call, exception ->
        call.respond(HttpStatusCode.BadRequest, ErrorResponse("VALIDATION_ERROR", exception.message))
    }
    exception<Exception> { call, exception ->
        call.respond(HttpStatusCode.InternalServerError, ErrorResponse("INTERNAL_ERROR", "Unexpected error"))
    }
}
```

`exception<T> { call, exception -> … }` matches the thrown type. Register concrete types
first and a catch-all `exception<Exception>` last; if no handler matches, Katalyst falls back
to default Ktor behavior.

## ktInject

Resolves a dependency inside any Katalyst Ktor block. It returns `Lazy<T>`, so declare it with
`by` — `val service by call.ktInject<T>()` gives you the `Lazy`, not the service:

```kotlin
val service by call.ktInject<AuthService>()     // on an ApplicationCall
val settings by ktInject<JwtSettingsService>()  // on a Route, Application or middleware
```

`ktInject` resolves from the same container that injects your services, so request handlers
get the exact same singletons.

## Container access

`katalystContainer()` (on `Application`) and `getKatalystContainer()` return the active
`KatalystContainer`; `verifyKatalystContainer()` asserts it is initialized. These are mainly
for advanced or framework-level code — application code uses `ktInject`.

## Module migration note

Older code importing WebSocket APIs from `io.github.darkryh.katalyst.websockets.*` still
compiles through a deprecated compatibility path, but new code should import from
`io.github.darkryh.katalyst.ktor.websocket`. The `enableWebSockets()` toggle remains in
`katalyst-websockets`.

## See also

- [Add routes, middleware, and exception handlers](../how-to/add-routes-and-middleware.md)
- [Add WebSockets](../how-to/add-websockets.md)
- [DI & auto-wiring](di-auto-wiring.md) — how these functions are discovered.

