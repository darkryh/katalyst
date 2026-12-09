package io.github.darkryh.katalyst.telemetry.capture

import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.core.di.getOrNull
import io.github.darkryh.katalyst.di.config.ServerConfiguration
import io.github.darkryh.katalyst.ktor.telemetry.HttpTelemetry
import io.github.darkryh.katalyst.telemetry.model.HttpSnapshot
import io.github.darkryh.katalyst.telemetry.model.RouteEntry
import io.github.darkryh.katalyst.telemetry.model.RouteStats
import io.github.darkryh.katalyst.telemetry.store.TelemetryStore
import io.github.darkryh.katalyst.di.KtorInstallationReport
import io.github.darkryh.katalyst.ktor.builder.ExceptionHandlerRegistry
import io.github.darkryh.katalyst.telemetry.model.ModuleInstallEntry
import io.ktor.server.application.pluginOrNull
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.websocket.WebSockets
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.getAllRoutes
import io.ktor.server.routing.path
import io.ktor.server.routing.routingRoot

class HttpCapturer : SubsystemCapturer {

    override val id: String = "http"

    override fun install(store: TelemetryStore) {
        store.httpProvider = provider@{
            val container = KatalystContainerProvider.currentOrNull() ?: return@provider null
            val serverConfig = container.getOrNull<ServerConfiguration>() ?: return@provider null

            val deployment = serverConfig.deployment
            val embedded = serverConfig.engine

            val engineId = embedded?.let { server ->
                runCatching {
                    val simpleName = server.engine.javaClass.simpleName
                    simpleName.removeSuffix("ApplicationEngine").ifBlank { simpleName }.lowercase()
                }.getOrNull()
            }

            val routes: List<RouteEntry> = embedded?.let { server ->
                runCatching {
                    server.application.routingRoot.getAllRoutes().map { leaf ->
                        RouteEntry(method = httpMethodOf(leaf), path = leaf.path)
                    }
                }.getOrDefault(emptyList())
            } ?: emptyList()

            val application = embedded?.application
            val installation = application?.let(KtorInstallationReport::snapshot)
            val bound = application?.let(KtorInstallationReport::boundAddresses)
            // The model has no top-level latency field, so the process-wide rollup travels as one
            // RouteStats entry tagged "(all requests)", ahead of the per-route entries.
            val measured = HttpTelemetry.latencyCount()
            val all = if (measured > 0) {
                val (p50, p95, max) = HttpTelemetry.latencyStats()
                listOf(RouteStats(ALL_REQUESTS_TEMPLATE, measured, p50, p95, max))
            } else {
                emptyList()
            }
            val perRoute = all + HttpTelemetry.routeTimings().map {
                RouteStats(it.template, it.count, it.p50Ms, it.p95Ms, it.maxMs)
            }

            HttpSnapshot(
                engineId = engineId,
                host = bound?.host ?: deployment.host,
                port = if (bound == null) deployment.port else bound.port ?: 0,
                sslPort = if (bound == null) deployment.sslPort else bound.sslPort,
                routes = routes,
                webSocketsPluginInstalled = application?.pluginOrNull(WebSockets) != null,
                statusPagesInstalled = application?.pluginOrNull(StatusPages) != null,
                exceptionHandlerCount = application?.let(ExceptionHandlerRegistry::installedExceptionCount) ?: 0,
                installPlan = installation?.entries.orEmpty().map {
                    ModuleInstallEntry(it.module, it.kind, it.order, it.installed)
                },
                droppedDuplicateModules = installation?.duplicates.orEmpty(),
                inFlight = HttpTelemetry.inFlight.get(),
                totalRequests = HttpTelemetry.total.get(),
                statusClassCounts = HttpTelemetry.statusClassCounts(),
                abortedByMiddleware = HttpTelemetry.abortedByMiddleware.get(),
                exceptionsHandled = HttpTelemetry.exceptionsHandled(),
                perRoute = perRoute,
            )
        }
    }

    /**
     * Reconstruct the HTTP method for a handler leaf by walking its lineage for the nearest
     * [HttpMethodRouteSelector]. Routes with no method constraint report `"ANY"`.
     */
    private fun httpMethodOf(leaf: RoutingNode): String {
        var current: RoutingNode? = leaf
        while (current != null) {
            val selector = current.selector
            if (selector is HttpMethodRouteSelector) {
                return selector.method.value
            }
            current = current.parent
        }
        return "ANY"
    }
}

/** Template of the process-wide latency entry in [HttpSnapshot.perRoute]. */
internal const val ALL_REQUESTS_TEMPLATE = "(all requests)"
