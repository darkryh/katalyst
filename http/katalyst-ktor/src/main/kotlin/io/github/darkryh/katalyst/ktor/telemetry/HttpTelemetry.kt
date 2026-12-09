package io.github.darkryh.katalyst.ktor.telemetry

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import kotlinx.coroutines.Job
import kotlin.coroutines.CoroutineContext
import io.ktor.server.engine.defaultExceptionStatusCode
import io.ktor.server.routing.RoutingFailureStatusCode
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.path
import io.ktor.http.HttpStatusCode
import io.ktor.util.AttributeKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.math.ceil

/**
 * Process-global, bounded HTTP request metrics. Written by an optional pipeline interceptor
 * ([installKatalystHttpTelemetry]) and read by the telemetry capturer. Framework-internal
 * (`@KatalystInternalApi`), a pure side-channel that never alters request handling.
 *
 * Memory is bounded by construction: a handful of atomic counters, a fixed ~6-entry status-class map,
 * and a fixed-bucket latency histogram (never a per-request list).
 */
@KatalystInternalApi
object HttpTelemetry {

    val inFlight = AtomicInteger(0)
    val total = AtomicLong(0)
    val abortedByMiddleware = AtomicLong(0)
    val exceptionsSeen = AtomicLong(0)
    private val handledExceptions = AtomicLong(0)

    /** Exceptions dispatched to a Katalyst-installed StatusPages mapping. */
    fun exceptionsHandled(): Long = handledExceptions.get()

    internal fun recordHandledException() {
        handledExceptions.incrementAndGet()
        recordException()
    }

    private val statusClasses = ConcurrentHashMap<String, AtomicLong>()
    private val latency = Buckets()
    private val routes = ConcurrentHashMap<String, Buckets>()

    /** A bounded rollup of completed requests for a registered route template. */
    data class RouteTiming(val template: String, val count: Long, val p50Ms: Double, val p95Ms: Double, val maxMs: Double)

    /** Reads route rollups. Unmatched requests and templates beyond the limit use fixed buckets. */
    fun routeTimings(): List<RouteTiming> = routes.entries.sortedBy { it.key }.map { (template, bucket) ->
        val (p50, p95, max) = bucket.stats()
        RouteTiming(template, bucket.count, p50, p95, max)
    }

    private fun routeBucket(template: String): Buckets = routes[template] ?: synchronized(routes) {
        routes[template] ?: run {
            val key = if (routes.size < 512 || template == "(unmatched)") template else "(other routes)"
            routes.getOrPut(key, ::Buckets)
        }
    }

    fun onStart() {
        inFlight.incrementAndGet()
        total.incrementAndGet()
    }

    fun onComplete(statusCode: Int?, durationMs: Long) = onComplete(statusCode, durationMs, null)

    internal fun onComplete(statusCode: Int?, durationMs: Long, template: String?) {
        inFlight.updateAndGet { if (it > 0) it - 1 else 0 }
        val cls = when (statusCode) {
            null -> "other"
            in 100..199 -> "1xx"
            in 200..299 -> "2xx"
            in 300..399 -> "3xx"
            in 400..499 -> "4xx"
            in 500..599 -> "5xx"
            else -> "other"
        }
        statusClasses.computeIfAbsent(cls) { AtomicLong(0) }.incrementAndGet()
        if (statusCode == HttpStatusCode.SwitchingProtocols.value) return
        latency.record(durationMs)
        if (template != null && template != "/internal" && !template.startsWith("/internal/")) {
            routeBucket(template).record(durationMs)
        }
    }

    fun recordException() {
        exceptionsSeen.incrementAndGet()
    }

    /** Called by the middleware chain when a request is short-circuited by a MiddlewareResult.Abort. */
    fun recordAbort() {
        abortedByMiddleware.incrementAndGet()
    }

    fun statusClassCounts(): Map<String, Long> = statusClasses.mapValues { it.value.get() }

    /** (p50, p95, max) request latency in ms over a fixed-bucket histogram. */
    fun latencyStats(): Triple<Double, Double, Double> = latency.stats()

    /** Requests measured by [latencyStats] (WebSocket upgrades are excluded). */
    fun latencyCount(): Long = latency.count

    /** Fixed-bucket, allocation-free latency histogram — bounded memory regardless of request volume. */
    private class Buckets(
        private val n: Int = 24,
        private val minMs: Double = 1.0,
        private val maxMs: Double = 300_000.0,
    ) {
        private val counts = AtomicLongArray(n)
        private val totalCount = AtomicLong(0)
        val count: Long get() = totalCount.get()
        private val maxBits = AtomicLong(java.lang.Double.doubleToLongBits(0.0))
        private val boundaries = DoubleArray(n) { i -> minMs * Math.pow(maxMs / minMs, i.toDouble() / (n - 1)) }

        fun record(ms: Long) {
            val v = ms.coerceAtLeast(0L).toDouble()
            val index = boundaries.binarySearch(v)
            val bucket = if (index >= 0) index else (-index - 1).coerceAtMost(n - 1)
            counts.incrementAndGet(bucket)
            totalCount.incrementAndGet()
            while (true) {
                val b = maxBits.get()
                if (v <= java.lang.Double.longBitsToDouble(b)) break
                if (maxBits.compareAndSet(b, java.lang.Double.doubleToLongBits(v))) break
            }
        }

        fun stats(): Triple<Double, Double, Double> {
            val tc = totalCount.get()
            if (tc == 0L) return Triple(0.0, 0.0, 0.0)
            fun pct(p: Double): Double {
                val rank = ceil(p * tc).toLong().coerceAtLeast(1)
                var cum = 0L
                for (i in 0 until n) {
                    cum += counts.get(i)
                    if (cum >= rank) return minOf(boundaries[i], java.lang.Double.longBitsToDouble(maxBits.get()))
                }
                return java.lang.Double.longBitsToDouble(maxBits.get())
            }
            return Triple(pct(0.50), pct(0.95), java.lang.Double.longBitsToDouble(maxBits.get()))
        }
    }
}

internal val httpTelemetryEnabled = AttributeKey<Unit>("katalyst.http.telemetry.enabled")
private val callTemplate = AttributeKey<String>("katalyst.http.telemetry.call-template")
private val routeTemplate = AttributeKey<String>("katalyst.http.telemetry.route-template")
private val upgraded = AttributeKey<Unit>("katalyst.http.telemetry.upgraded")

// Ktor's engine enters this callback after committing 101, before waiting for the session job.
private class ObservedUpgrade(
    private val delegate: OutgoingContent.ProtocolUpgrade,
    private val onUpgrade: () -> Unit,
) : OutgoingContent.ProtocolUpgrade() {
    override val headers get() = delegate.headers
    override val contentType get() = delegate.contentType
    override val contentLength get() = delegate.contentLength
    override fun trailers() = delegate.trailers()
    override fun <T : Any> getProperty(key: AttributeKey<T>): T? = delegate.getProperty(key)
    override fun <T : Any> setProperty(key: AttributeKey<T>, value: T?) = delegate.setProperty(key, value)

    override suspend fun upgrade(
        input: ByteReadChannel,
        output: ByteWriteChannel,
        engineContext: CoroutineContext,
        userContext: CoroutineContext,
    ): Job {
        onUpgrade()
        return delegate.upgrade(input, output, engineContext, userContext)
    }
}

/**
 * Install the Katalyst HTTP telemetry interceptor on the [Application] pipeline. Wraps the
 * whole application call, including StatusPages to record in-flight count, throughput, status-class mix and
 * latency. It only ever reads/records — it re-throws any downstream failure unchanged.
 */
@KatalystInternalApi
@OptIn(io.ktor.utils.io.InternalAPI::class)
fun installKatalystHttpTelemetry(application: Application) {
    if (application.attributes.contains(httpTelemetryEnabled)) return
    application.attributes.put(httpTelemetryEnabled, Unit)
    val subscription = application.monitor.subscribe(RoutingRoot.RoutingCallStarted) { routingCall ->
        if (routingCall.application === application) {
            val route = routingCall.route
            val template = route.attributes.getOrNull(routeTemplate) ?: route.attributes.computeIfAbsent(routeTemplate) {
                route.path.ifBlank { "/" }
            }
            routingCall.attributes.put(callTemplate, template)
        }
    }
    application.coroutineContext[Job]?.invokeOnCompletion { subscription.dispose() }
    val upgradePhase = io.ktor.util.pipeline.PipelinePhase("KatalystHttpUpgrade")
    application.sendPipeline.insertPhaseBefore(ApplicationSendPipeline.Engine, upgradePhase)
    application.sendPipeline.intercept(upgradePhase) {
        val upgrade = subject as? OutgoingContent.ProtocolUpgrade ?: return@intercept
        val attributes = call.attributes
        proceedWith(ObservedUpgrade(upgrade) {
            if (!attributes.contains(upgraded)) {
                attributes.put(upgraded, Unit)
                HttpTelemetry.onComplete(HttpStatusCode.SwitchingProtocols.value, durationMs = 0)
            }
        })
    }
    // Register before StatusPages adds its CallFailed phase, so its response is included in this span.
    val phase = io.ktor.util.pipeline.PipelinePhase("KatalystHttpTelemetry")
    application.insertPhaseBefore(ApplicationCallPipeline.Setup, phase)
    application.intercept(phase) {
        HttpTelemetry.onStart()
        val startNanos = System.nanoTime()
        var fallbackStatus: HttpStatusCode? = null
        try {
            proceed()
            fallbackStatus = call.attributes.getOrNull(RoutingFailureStatusCode) ?: HttpStatusCode.NotFound
        } catch (cause: Throwable) {
            HttpTelemetry.recordException()
            fallbackStatus = defaultExceptionStatusCode(cause)
                ?: if (cause is kotlinx.coroutines.CancellationException || cause is io.ktor.utils.io.errors.IOException) null
                else HttpStatusCode.InternalServerError
            throw cause
        } finally {
            val status = if (call.response.isCommitted) call.response.status() ?: fallbackStatus else fallbackStatus
            if (!call.attributes.contains(upgraded)) {
                HttpTelemetry.onComplete(
                    status?.value,
                    (System.nanoTime() - startNanos) / 1_000_000,
                    call.attributes.getOrNull(callTemplate) ?: "(unmatched)",
                )
            }
        }
    }
}
