# Configure application readiness

Use a readiness probe to let Kubernetes or a load balancer decide when an instance can take
traffic. Replace any hardcoded readiness route with this top-level function in a package covered
by `scanPackages`.

```kotlin
import io.github.darkryh.katalyst.ktor.builder.katalystReadiness
import io.ktor.server.routing.Route

fun Route.readinessRoutes() = katalystReadiness()
```

This serves `GET /readiness`. Pass another path to `katalystReadiness` if your deployment uses
one. When using Ktor `Authentication`, keep the probe outside `authenticate { … }` and apply
authentication to the routes that require it. If you enforce authentication in global middleware,
exempt the probe path there as well. Katalyst writes the JSON response directly, so the route
works without a content negotiation plugin.

The endpoint returns 200 when the application can take traffic and 503 while it is starting,
stopping, or failing an application check. Before HTTP is listening and once the listener has
stopped, the probe may receive a connection failure. An engine that has stopped admitting
requests can return its own 503 before the request reaches the route. Both outcomes should
remove the instance from traffic.

## Add a dependency check

Readiness follows the lifecycle alone by default. If the application needs a database to serve
traffic, put a check like this in a scanned package. Katalyst injects the `SqlExecutor` supplied
by the configured database.

```kotlin
import io.github.darkryh.katalyst.core.lifecycle.ReadinessCheck
import io.github.darkryh.katalyst.core.lifecycle.ReadinessResult
import io.github.darkryh.katalyst.database.SqlExecutor

class DatabaseReadiness(private val sql: SqlExecutor) : ReadinessCheck {
    override suspend fun check(): ReadinessResult =
        if (sql.queryOne("SELECT 1") { it.getInt(1) } == 1) {
            ReadinessResult.Ready
        } else {
            ReadinessResult.NotReady("Database did not return the expected result")
        }
}
```

A query exception fails readiness automatically, with the details in the application log.
Keep returned reasons safe for probe callers. Readiness checks share singleton instances
across concurrent requests. Use lightweight, cancellation-cooperative checks and configure
the database pool and JDBC driver with their own connection and query deadlines. A coroutine
timeout cannot interrupt a blocking JDBC call while the driver has control.

## Configure the traffic probe

Add a `readinessProbe` to the container spec and use the application's HTTP port.

```yaml
readinessProbe:
  httpGet:
    path: /readiness
    port: 8080
  periodSeconds: 5
  timeoutSeconds: 3
  failureThreshold: 1
```

This setup makes Kubernetes withhold Service traffic until the probe succeeds and remove the
instance from Service traffic after a failed probe. Keep the probe's deadline above
[`readiness.check-timeout-ms`](../reference/configuration.md#readiness-keys) so the application can
return its failure report before the client gives up. [Kubernetes probe configuration](https://kubernetes.io/docs/tasks/configure-pod-container/configure-liveness-readiness-startup-probes/)

For a load balancer, configure an HTTP GET health check against each backend's probe path.
Expect 200 and treat other statuses, connection failures, and timeouts as unavailable.

Liveness is outside the scope of application readiness. Use a separate plain Ktor route for a
liveness probe so that a temporary dependency failure only affects traffic eligibility.

See the [Ktor readiness reference](../reference/ktor.md#katalystreadiness) for the response format
and lifecycle states.
