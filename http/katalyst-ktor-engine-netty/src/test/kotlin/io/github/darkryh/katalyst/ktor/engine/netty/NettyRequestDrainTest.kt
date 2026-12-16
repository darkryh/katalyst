package io.github.darkryh.katalyst.ktor.engine.netty

import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.ApplicationStopPreparing
import io.ktor.server.application.call
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NettyRequestDrainTest {
    @Test
    fun `shutdown waits for pending Netty writes after the request handler returns`() {
        val drain = NettyRequestDrain(5_000)
        val started = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val child = CompletableFuture<CompletableJob>()
        val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            drain.install(this)
            intercept(ApplicationCallPipeline.Monitoring) {
                // Keep the engine's response job incomplete after the HTTP body has arrived.
                child.complete(Job((call as NettyApplicationCall).responseWriteJob))
            }
            routing { get("/") { call.respondText("ok") } }
        }
        server.start()
        try {
            val port = runBlocking { server.engine.resolvedConnectors().single().port }
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/"))
                .timeout(Duration.ofSeconds(5)).build()
            HttpClient.newHttpClient().use { client ->
                assertEquals("ok", client.send(request, HttpResponse.BodyHandlers.ofString()).body())
                val pending = child.get(5, TimeUnit.SECONDS)
                thread(isDaemon = true) {
                    started.countDown()
                    drain.stopAcceptingAndDrain()
                    drained.countDown()
                }
                try {
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    assertFalse(drained.await(250, TimeUnit.MILLISECONDS))
                } finally {
                    pending.complete()
                }
                assertTrue(drained.await(2, TimeUnit.SECONDS))
            }
        } finally {
            child.getNow(null)?.complete()
            server.stop()
        }
    }

    @Test
    fun `shutdown rejects new work but completes an admitted HTTP response`() {
        val entered = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val stopping = CountDownLatch(1)
        val drain = NettyRequestDrain(gracePeriodMillis = 5_000)
        val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            drain.install(this)
            routing {
                get("/held") {
                    entered.countDown()
                    release.await()
                    call.respondText("completed")
                }
                get("/new") { call.respondText("admitted") }
            }
        }
        server.engineConfig.shutdownGracePeriod = 0
        server.monitor.subscribe(ApplicationStopPreparing) {
            stopping.countDown()
            drain.stopAcceptingAndDrain()
        }

        server.start()
        var shutdown: Thread? = null
        try {
            val port = runBlocking { server.engine.resolvedConnectors().single().port }
            fun request(path: String) = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/$path"))
                .timeout(Duration.ofSeconds(4)).build()

            HttpClient.newHttpClient().use { client ->
                val first = client.sendAsync(request("held"), HttpResponse.BodyHandlers.ofString())
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    shutdown = thread(isDaemon = true) { server.stop() }
                    assertTrue(stopping.await(5, TimeUnit.SECONDS))
                    val status = generateSequence {
                        client.send(request("new"), HttpResponse.BodyHandlers.discarding()).statusCode()
                    }.take(20).firstOrNull { it == 503 }
                    assertEquals(503, status)
                    assertFalse(first.isDone)
                } finally {
                    release.complete(Unit)
                }
                val completed = first.get(5, TimeUnit.SECONDS)
                assertEquals(200, completed.statusCode())
                assertEquals("completed", completed.body())
            }
        } finally {
            release.complete(Unit)
            if (shutdown == null) server.stop() else shutdown.join(7_000)
        }
        assertFalse(checkNotNull(shutdown).isAlive)
    }
}
