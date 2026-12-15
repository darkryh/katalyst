package io.github.darkryh.katalyst.telemetry.capture

import io.github.darkryh.katalyst.config.yaml.EnvironmentVariableSubstitutor
import io.github.darkryh.katalyst.config.yaml.YamlConfigurationSource
import io.github.darkryh.katalyst.config.yaml.YamlProfileLoader
import io.github.darkryh.katalyst.config.yaml.enableYamlConfiguration
import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.core.lifecycle.ApplicationShutdown
import io.github.darkryh.katalyst.di.feature.enableEvents
import io.github.darkryh.katalyst.di.katalystApplication
import io.github.darkryh.katalyst.koin.KoinBeanEngine
import io.github.darkryh.katalyst.ktor.telemetry.HttpTelemetry
import io.github.darkryh.katalyst.migrations.extensions.enableMigrations
import io.github.darkryh.katalyst.scheduler.enableScheduler
import io.github.darkryh.katalyst.telemetry.model.MigrationState
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.github.darkryh.katalyst.telemetry.capture.inventoryfixture.WidgetGate
import io.github.darkryh.katalyst.telemetry.model.TelemetrySnapshot
import io.github.darkryh.katalyst.telemetry.store.TelemetryStore
import io.github.darkryh.katalyst.websockets.enableWebSockets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LiveSnapshotIntegrationTest {
    @Test
    fun `snapshot describes a booted AOT application and its traffic`() {
        WidgetGate.entered = CompletableDeferred()
        WidgetGate.release = CompletableDeferred()
        @Suppress("UNCHECKED_CAST")
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { } as
            EmbeddedServer<ApplicationEngine, ApplicationEngine.Configuration>
        val bootFailure = AtomicReference<Throwable>()
        val app = thread(isDaemon = true, name = "telemetry-inventory-app") {
            runCatching {
                katalystApplication {
                    engine(server)
                    beanEngine(KoinBeanEngine)
                    scanPackages("io.github.darkryh.katalyst.telemetry.capture.inventoryfixture")
                    features {
                        enableYamlConfiguration(inventoryConfiguration())
                        enableEvents()
                        enableScheduler()
                        enableMigrations()
                        enableWebSockets {
                            maxFrameSize = 131_072
                        }
                    }
                    database(
                        DatabaseConfig(
                            url = "jdbc:h2:mem:telemetry-inventory-${System.nanoTime()}",
                            driver = "org.h2.Driver",
                            username = "sa",
                            password = "",
                            maxPoolSize = 1,
                            minIdleConnections = 1,
                        ),
                    )
                    schema { createMissing() }
                }
            }.onFailure(bootFailure::set)
        }

        try {
            val before = awaitSnapshot(bootFailure) { it.health.bootComplete && it.boot?.actualWallClockMs != null }
            assertEquals("telemetry-inventory", before.meta.appName)
            val boot = assertNotNull(before.boot)
            assertTrue(boot.actualWallClockMs!! >= boot.totalBootstrapTimeMs!!)
            assertTrue(boot.phases.all { it.startedAtEpochMs != null && it.endedAtEpochMs != null })
            assertTrue(boot.warnings.isEmpty())
            val wiring = assertNotNull(before.wiring)
            assertTrue(wiring.isValid)
            assertTrue(wiring.nodeCount >= 3)
            assertTrue(wiring.edgeCount >= 3)
            assertTrue(wiring.koinProvidedTypes > 0)
            val order = wiring.instantiationOrder
            assertTrue(order.indexOfFirst { it.endsWith(".WidgetRepository") } in 0 until order.indexOfFirst { it.endsWith(".WidgetService") })
            val registries = assertNotNull(wiring.registries)
            assertTrue(registries.beanCount > wiring.nodeCount)
            assertEquals(1, registries.tableCount)
            assertTrue(
                registries.features.containsAll(listOf("yaml-configuration", "events", "telemetry", "websockets", "migrations", "scheduler")),
            )
            assertEquals(1, assertNotNull(before.events).subscriberCount)
            assertEquals(1, assertNotNull(before.events).subscriptions.single().handlers.size)
            val transactions = assertNotNull(before.transactions)
            assertEquals(listOf("Persistence", "Events"), transactions.adapters.map { it.name })
            assertEquals(listOf(10, 5), transactions.adapters.map { it.priority })
            assertEquals(listOf(false, true), transactions.adapters.map { it.critical })
            assertEquals("REPEATABLE_READ", transactions.isolationEffective)
            val config = assertNotNull(before.config)
            assertTrue(config.bindingActive)
            assertTrue(config.filesLoaded.values.all { it } && config.filesLoaded.size == 2)
            assertTrue(config.entries.any { it.key == "widget.label" && it.provenance == "application-telemetry-test.yaml" })
            assertTrue(config.envLedger.isNotEmpty())
            assertTrue(config.requiredKeys.any { it.key == "ktor.deployment.port" && it.present })
            val scheduler = assertNotNull(before.scheduler)
            assertEquals(1, scheduler.discoveredCount)
            assertTrue(scheduler.registeredCount > 0)
            assertNotNull(scheduler.jobs.single { it.name == "widgets.audit" }.nextFireEpochMs)
            val migrations = assertNotNull(before.migrations)
            assertTrue(migrations.statusReady && migrations.historyReadable)
            val migration = migrations.entries.single()
            assertEquals(MigrationState.APPLIED, migration.state)
            assertTrue(assertNotNull(migration.checksumCode).matches(Regex("[0-9a-f]{64}")))
            assertFalse(migration.checksumCode == migration.id)
            assertEquals(migration.checksumCode, migration.checksumDb)

            val http = assertNotNull(before.http)
            assertEquals(registries.ktorModuleCount, http.installPlan.size)
            assertTrue(http.installPlan.all { it.installed })
            assertEquals(http.installPlan.map { it.order }.sorted(), http.installPlan.map { it.order })
            assertTrue(http.installPlan.any { "widgetExceptions" in it.module })
            assertTrue(http.routes.any { it.path == "/widgets/{id}" && it.method == "GET" })
            assertTrue(http.statusPagesInstalled)
            assertEquals(1, http.exceptionHandlerCount)
            assertTrue(http.webSocketsPluginInstalled)
            val webSockets = assertNotNull(before.webSockets)
            assertTrue(webSockets.enabledFlag && webSockets.pluginInstalled)
            assertTrue(webSockets.keepaliveDisabled)
            assertFalse(webSockets.frameSizeUnbounded)
            assertEquals(131_072L, webSockets.maxFrameSizeBytes)
            assertEquals(15_000L, webSockets.timeoutMs)
            assertFalse(webSockets.masking)
            assertEquals(listOf("/widgets/live"), webSockets.routePaths)
            assertTrue(http.port > 0)

            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build().use { client ->
                fun request(path: String) = HttpRequest.newBuilder(URI("http://127.0.0.1:${http.port}$path"))
                    .timeout(Duration.ofSeconds(5)).build()
                val noBody = HttpResponse.BodyHandlers.discarding()
                try {
                    assertEquals(200, client.send(request("/widgets/1"), noBody).statusCode())
                    assertEquals(422, client.send(request("/widgets/2"), noBody).statusCode())
                    assertEquals(500, client.send(request("/widgets/4"), noBody).statusCode())
                    assertEquals(200, client.send(request("/widgets/3"), noBody).statusCode())
                    assertEquals(404, client.send(request("/missing-path"), noBody).statusCode())
                    assertEquals(200, client.send(request("/internal/telemetry-test"), noBody).statusCode())
                    val held = client.sendAsync(request("/widgets/9"), noBody)
                    runBlocking { withTimeout(5_000) { WidgetGate.entered.await() } }
                    val open = assertNotNull(awaitSnapshot(bootFailure) { it.http?.inFlight == 1 }.transactions)
                    assertEquals("ACTIVE", open.inFlight.single().scopeState)
                    val queued = client.sendAsync(request("/widgets/10"), noBody)
                    val busy = assertNotNull(awaitSnapshot(bootFailure) {
                        // One coroutine owns the connection. The other must suspend before Hikari.
                        it.transactions?.inFlight?.map { tx -> tx.scopeState }?.sorted() ==
                            listOf("ACTIVE", "WAITING_FOR_PERMIT") &&
                            it.persistence?.pool?.let { pool ->
                                pool.active == 1 && pool.idle == 0 && pool.pending == 0
                            } == true
                    }.persistence?.pool)
                    assertEquals(1, busy.total)
                    WidgetGate.release.complete(Unit)
                    assertEquals(200, held.get(5, TimeUnit.SECONDS).statusCode())
                    assertEquals(200, queued.get(5, TimeUnit.SECONDS).statusCode())

                    val rested = awaitSnapshot(bootFailure) {
                        it.http?.inFlight == 0 && it.persistence?.pool?.let { pool ->
                            pool.active == 0 && pool.idle == 1 && pool.pending == 0
                        } == true
                    }
                    val latencyBeforeUpgrade = HttpTelemetry.latencyStats()
                    val socket = client.newWebSocketBuilder().buildAsync(
                        URI("ws://127.0.0.1:${http.port}/widgets/live"),
                        object : WebSocket.Listener {},
                    ).get(5, TimeUnit.SECONDS)
                    try {
                        val whileOpen = awaitSnapshot(bootFailure) { it.webSockets?.activeSessions == 1 }
                        val duringUpgrade = assertNotNull(whileOpen.http)
                        assertEquals(0, duringUpgrade.inFlight)
                        assertEquals(
                            1L,
                            duringUpgrade.statusClassCounts.getOrDefault("1xx", 0) -
                                assertNotNull(rested.http).statusClassCounts.getOrDefault("1xx", 0),
                        )
                        assertEquals(latencyBeforeUpgrade, HttpTelemetry.latencyStats())
                        assertTrue(duringUpgrade.perRoute.none { it.template == "/widgets/live" })
                    } finally {
                        socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS)
                    }
                    awaitSnapshot(bootFailure) { it.webSockets?.let { ws -> ws.closed > webSockets.closed } == true }
                    assertEquals(latencyBeforeUpgrade, HttpTelemetry.latencyStats())
                } finally {
                    WidgetGate.release.complete(Unit)
                }
            }

            val after = awaitSnapshot(bootFailure) { it.http?.let { requests -> requests.inFlight == 0 && requests.totalRequests - http.totalRequests == 9L } == true }
            val requests = assertNotNull(after.http)
            assertEquals(2L, requests.statusClassCounts.getOrDefault("4xx", 0) - http.statusClassCounts.getOrDefault("4xx", 0))
            assertEquals(1L, requests.statusClassCounts.getOrDefault("5xx", 0) - http.statusClassCounts.getOrDefault("5xx", 0))
            assertEquals(1L, requests.exceptionsHandled - http.exceptionsHandled)
            assertEquals(6, requests.perRoute.single { it.template == "/widgets/{id}" }.count.toInt())
            // The process-wide rollup the inspector's "Latency (all)" line reads.
            val all = requests.perRoute.first()
            assertEquals("(all requests)", all.template)
            assertTrue(all.count >= 6 && all.p50Ms <= all.p95Ms && all.p95Ms <= all.maxMs, "$all")
            assertTrue(requests.routes.any { it.path == "/internal/telemetry-test" })
            assertTrue(requests.perRoute.none { it.template in setOf("/widgets/1", "/missing-path", "/internal/telemetry-test") })
            val persistence = assertNotNull(after.persistence)
            assertEquals(3, persistence.saveCount.toInt())
            assertEquals(2, persistence.insertBranch.toInt())
            assertEquals(1, persistence.updateBranch.toInt())
            assertEquals(0, persistence.updateToInsertFallback.toInt())
            assertTrue(persistence.findByIdHits >= 1)
            assertEquals(1, persistence.findByIdMisses.toInt())
            assertEquals(1, persistence.deleteCount.toInt())
            assertEquals(0, persistence.mappingValidationFailures.toInt())
            assertEquals(1, persistence.sqlFailures.toInt())
            assertEquals(1, assertNotNull(persistence.pool).liveDataSourceCount)
            assertEquals(
                assertNotNull(before.persistence?.pool).connectionTimeouts,
                assertNotNull(persistence.pool).connectionTimeouts,
            )
            assertTrue(assertNotNull(after.transactions).inFlight.isEmpty())
            val events = assertNotNull(after.events)
            assertEquals(1L, events.totalPublished - assertNotNull(before.events).totalPublished)
            val eventType = events.subscriptions.single().eventType
            assertEquals(1L, events.perType.single { it.eventType == eventType }.published)
            assertTrue(events.perType.none { it.eventType == "WidgetVisited" })
        } finally {
            WidgetGate.release.complete(Unit)
            ApplicationShutdown.request("live snapshot integration test")
            app.join(10_000)
            assertFalse(app.isAlive, "embedded application stopped")
        }
        bootFailure.get()?.let { throw AssertionError("test application failed", it) }
    }

    private fun awaitSnapshot(
        failure: AtomicReference<Throwable>,
        ready: (TelemetrySnapshot) -> Boolean,
    ): TelemetrySnapshot {
        repeat(600) {
            failure.get()?.let { error -> throw AssertionError("test application failed", error) }
            val store = TelemetryStore.active
            // Poll readiness without issuing a migration-history query against the one-slot
            // pool while the feature is still applying its startup migration.
            if (store?.healthProvider?.invoke()?.bootComplete == true) {
                store.snapshot().takeIf(ready)?.let { return it }
            }
            Thread.sleep(25)
        }
        error("application telemetry did not reach the expected state")
    }
}

internal fun inventoryConfiguration() = YamlConfigurationSource(
    YamlProfileLoader(
        baseConfigFile = "telemetry-test.yaml",
        environmentReader = { name -> "telemetry-test".takeIf { name == "KATALYST_PROFILE" } },
        propertyReader = { null },
    ),
    EnvironmentVariableSubstitutor(envProvider = { key ->
        if (key == "TEST_OWNER") "test-owner" else null
    }),
)
