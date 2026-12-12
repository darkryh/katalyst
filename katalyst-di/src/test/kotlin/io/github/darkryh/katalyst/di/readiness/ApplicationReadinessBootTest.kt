package io.github.darkryh.katalyst.di.readiness

import io.github.darkryh.katalyst.core.lifecycle.ReadinessReport
import io.github.darkryh.katalyst.core.lifecycle.ReadinessState
import io.github.darkryh.katalyst.di.config.ApplicationConfigProvider
import io.github.darkryh.katalyst.di.feature.KatalystFeature
import io.github.darkryh.katalyst.di.feature.katalystBeanModule
import io.github.darkryh.katalyst.di.katalystApplication
import io.github.darkryh.katalyst.di.lifecycle.InitializerFailedException
import katalyst.ditest.readiness.BootObservations
import io.github.darkryh.katalyst.koin.KoinBeanEngine
import io.github.darkryh.katalyst.ktor.engine.cio.CioServer
import io.github.darkryh.katalyst.ktor.engine.jetty.JettyServer
import io.github.darkryh.katalyst.ktor.engine.netty.NettyServer
import io.ktor.server.application.ApplicationStarting
import io.ktor.server.application.ServerReady
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ApplicationReadinessBootTest {
    @Test
    fun `real Netty boot waits for ready hooks and becomes unready before draining`() =
        assertReadinessLifecycle(NettyServer::build, nettyDrainGate = true)

    @Test
    fun `real Jetty boot waits for ready hooks and becomes unready before draining`() =
        assertReadinessLifecycle(JettyServer::build, nettyDrainGate = false)

    @Test
    fun `real CIO boot waits for ready hooks and becomes unready before draining`() =
        assertReadinessLifecycle(CioServer::build, nettyDrainGate = false)

    private fun assertReadinessLifecycle(
        newEngine: () -> EmbeddedServer<ApplicationEngine, ApplicationEngine.Configuration>,
        nettyDrainGate: Boolean,
    ) {
        val observations = BootObservations()
        val boot = Boot(observations, newEngine)
        try {
            assertEquals(ReadinessReport(ReadinessState.STARTING), observations.startup.read())
            assertEquals(ReadinessReport(ReadinessState.STARTING), observations.duringReadyHook.read())
            val readiness = observations.readiness.read()
            val port = runBlocking { boot.server.get(15, TimeUnit.SECONDS).engine.resolvedConnectors().single().port }

            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().use { client ->
                val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/readiness"))
                    .timeout(Duration.ofSeconds(15)).build()
                val asText = HttpResponse.BodyHandlers.ofString()
                val starting = client.send(request, asText)
                assertEquals(503, starting.statusCode())
                assertContains(starting.body(), "\"state\":\"STARTING\"")

                observations.releaseReadyHook.complete(Unit)
                boot.ready.get(15, TimeUnit.SECONDS)
                assertEquals(ReadinessReport(ReadinessState.READY), runBlocking { readiness.check() })
                assertEquals(200, client.send(request, asText).statusCode())

                observations.holdNextCheck.set(true)
                val inFlight = client.sendAsync(request, asText)
                observations.checkEntered.read()
                val stopping = boot.stop()
                try {
                    if (nettyDrainGate) {
                        // Netty's drain gate returns a bare 503 for new calls. The admitted check still
                        // holds the gate open, so readiness must already be STOPPING at this point.
                        val rejected = generateSequence { client.send(request, asText) }
                            .take(50).firstOrNull { it.statusCode() == 503 && it.body().isEmpty() }
                        assertTrue(rejected != null, "Netty did not start draining")
                    } else {
                        // Jetty and CIO have no drain gate. The in-flight probe holds the stop open, so
                        // readiness dropping while it is still pending proves it drops before the drain ends.
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                        while (readiness.state != ReadinessState.STOPPING && System.nanoTime() < deadline) {
                            Thread.sleep(10)
                        }
                    }
                    assertEquals(ReadinessState.STOPPING, readiness.state)
                    assertFalse(inFlight.isDone)
                } finally {
                    observations.releaseCheck.complete(Unit)
                }

                val stopped = inFlight.get(10, TimeUnit.SECONDS)
                assertEquals(503, stopped.statusCode())
                assertContains(stopped.body(), "\"state\":\"STOPPING\"")
                stopping.get(15, TimeUnit.SECONDS)
            }
            assertEquals(ReadinessReport(ReadinessState.STOPPING), observations.shutdown.read())
            assertEquals(ReadinessReport(ReadinessState.STOPPING), runBlocking { readiness.check() })
            boot.finished.get(15, TimeUnit.SECONDS).getOrThrow()
        } finally {
            boot.close()
        }
    }

    @Test
    fun `failed startup hook never makes the application ready`() =
        assertFailedBoot(BootObservations(failStartup = true), "startup hook failed")

    @Test
    fun `failed ready hook never makes the application ready`() =
        assertFailedBoot(BootObservations(failReady = true), "ready hook failed")

    @Test
    fun `katalystApplication throws the ready hook failure itself, not an engine stop error`() {
        // Pins the ready hook's error being masked by the engine stop that follows it.
        val observations = BootObservations(failReady = true)
        val boot = Boot(observations)
        try {
            observations.releaseReadyHook.complete(Unit)
            val failure = checkNotNull(boot.finished.get(15, TimeUnit.SECONDS).exceptionOrNull())
            assertTrue(failure is InitializerFailedException, failure.stackTraceToString())
            assertContains(failure.message.orEmpty(), "ready hook failed")
        } finally {
            boot.close()
        }
    }

    private fun assertFailedBoot(observations: BootObservations, message: String) {
        val boot = Boot(observations)
        try {
            observations.releaseReadyHook.complete(Unit)
            val failure = checkNotNull(boot.finished.get(15, TimeUnit.SECONDS).exceptionOrNull())
            assertTrue(generateSequence(failure) { it.cause }.any { it.message == message }, failure.stackTraceToString())
            assertEquals(ReadinessReport(ReadinessState.STARTING), observations.startup.read())
            if (observations.failReady) {
                assertEquals(ReadinessReport(ReadinessState.STARTING), observations.duringReadyHook.read())
            }
            assertEquals(ReadinessReport(ReadinessState.STOPPING), observations.shutdown.read())
            assertEquals(ReadinessState.STOPPING, observations.readiness.read().state)
            assertFalse(boot.ready.isDone)
        } finally {
            boot.close()
        }
    }

    private fun <T> Deferred<T>.read(): T = runBlocking { withTimeout(15_000) { await() } }

    private class Boot(
        private val observations: BootObservations,
        private val newEngine: () -> EmbeddedServer<ApplicationEngine, ApplicationEngine.Configuration> = NettyServer::build,
    ) {
        val server = CompletableFuture<EmbeddedServer<ApplicationEngine, ApplicationEngine.Configuration>>()
        val ready = CompletableFuture<Unit>()
        val finished = CompletableFuture<Result<Unit>>()
        private var stopping: CompletableFuture<Unit>? = null

        init {
            thread(name = "readiness-test-boot", isDaemon = true) {
                finished.complete(runCatching {
                    katalystApplication(
                        arrayOf(
                            "-port=0",
                            "-host=127.0.0.1",
                            "-P:ktor.deployment.shutdownGracePeriod=5000",
                            "-P:ktor.deployment.shutdownTimeout=7000",
                        ),
                    ) {
                        val netty = newEngine()
                        engine(netty)
                        beanEngine(KoinBeanEngine)
                        configuration(ApplicationConfigProvider(MapApplicationConfig(
                            "readiness.check-timeout-ms" to "20000",
                            "ktor.deployment.host" to "127.0.0.1",
                            "ktor.deployment.port" to "8080",
                            "ktor.deployment.connectionGroupSize" to "1",
                            "ktor.deployment.workerGroupSize" to "1",
                            "ktor.deployment.callGroupSize" to "1",
                            "ktor.deployment.maxInitialLineLength" to "4096",
                            "ktor.deployment.maxHeaderSize" to "8192",
                            "ktor.deployment.maxChunkSize" to "8192",
                            "ktor.deployment.connectionIdleTimeoutMs" to "180000",
                        )))
                        feature(object : KatalystFeature {
                            override val id = "readiness-test"
                            override fun provideBeanModules() = listOf(katalystBeanModule { single { observations } })
                        })
                        scanPackages("katalyst.ditest.readiness")
                        // This subscriber belongs after Katalyst's ServerReady handler, which is
                        // added after this builder returns. The test subscribes during startup instead.
                        netty.monitor.subscribe(ApplicationStarting) {
                            netty.monitor.subscribe(ServerReady) {
                                if (runBlocking { observations.readiness.await() }.state == ReadinessState.READY) {
                                    ready.complete(Unit)
                                }
                            }
                        }
                        server.complete(netty)
                    }
                })
            }
        }

        fun stop(): CompletableFuture<Unit> {
            val done = CompletableFuture<Unit>()
            stopping = done
            thread(name = "readiness-test-stop", isDaemon = true) {
                runCatching { server.get(15, TimeUnit.SECONDS).stop() }.fold(
                    { done.complete(Unit) },
                    { done.completeExceptionally(it) },
                )
            }
            return done
        }

        fun close() {
            observations.releaseReadyHook.complete(Unit)
            observations.releaseCheck.complete(Unit)
            if (!finished.isDone) (stopping ?: stop()).get(15, TimeUnit.SECONDS)
            finished.get(15, TimeUnit.SECONDS)
        }
    }
}
