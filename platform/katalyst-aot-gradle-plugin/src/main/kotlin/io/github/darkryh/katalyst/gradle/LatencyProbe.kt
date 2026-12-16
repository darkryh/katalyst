package io.github.darkryh.katalyst.gradle

import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/** Open-loop GET load. Include client scheduling delay so a stall cannot silently lower the offered rate. */
internal class LatencyProbe(private val settings: NativeLatency, origin: String) {
    private val rate = settings.requestsPerSecond.get()
    private val duration = settings.durationSeconds.get()
    private val warmup = settings.warmupSeconds.get()
    private val concurrency = settings.concurrency.get()
    private val timeout = settings.requestTimeoutSeconds.get()
    private val limit = settings.maxP99Millis.orNull
    private val request: HttpRequest

    init {
        val path = settings.path.get()
        require(path.startsWith('/') && !path.startsWith("//") && '#' !in path) { "Expected a local absolute HTTP path" }
        require(rate > 0 && warmup >= 0 && duration > 0 && concurrency > 0 && timeout > 0) {
            "Set positive rate, duration, concurrency and timeout, and nonnegative warmup"
        }
        require(rate.toLong() * duration in 100..10_000_000 && rate.toLong() * warmup <= 10_000_000) {
            "Use 100 to 10,000,000 measured requests and at most 10,000,000 warmup requests"
        }
        require(limit == null || limit > 0) { "maxP99Millis must be positive" }
        request = HttpRequest.newBuilder(URI(origin + path)).apply {
            settings.headers.get().forEach { (name, value) -> header(name, value) }
        }.timeout(Duration.ofSeconds(timeout.toLong())).GET().build()
    }

    fun run(client: HttpClient, report: File) {
        val warm = Phase(rate * warmup)
        sample(client, warm, null)
        val measured = Phase(if (warm.passed) rate * duration else 0)
        val samples = LongArray(measured.size)
        sample(client, measured, samples)
        // Compact successful timings in place. Large probes can schedule ten million requests.
        var successes = 0
        for (elapsed in samples) if (elapsed > 0) samples[successes++] = elapsed
        samples.sort(0, successes)
        fun latency(percent: Int) = if (successes == 0) null else percentile(samples, percent, successes)
        val p99 = latency(99)
        val passed = warm.passed && measured.passed && p99 != null && (limit == null || p99 <= limit)
        report.parentFile.mkdirs()
        report.writeText(
            """{"requests":$successes,"requestsPerSecond":$rate,"p50Millis":${latency(50)},""" +
                """"p95Millis":${latency(95)},"p99Millis":$p99,"passed":$passed,""" +
                """"warmup":${warm.json()},"measurement":${measured.json()}}""",
        )
        for (phase in listOf(warm, measured)) {
            phase.failure.get()?.let { throw it }
            check(phase.unsent == 0) {
                "Load exceeded $concurrency outstanding requests at $rate requests/s. See $report"
            }
        }
        check(passed) { "p99 was $p99 ms, above $limit ms. See $report" }
    }

    private class Phase(val size: Int) {
        var unsent = 0
        val httpErrors = AtomicInteger()
        val clientErrors = AtomicInteger()
        val failure = AtomicReference<Throwable>()
        val passed get() = unsent == 0 && failure.get() == null

        fun json() = """{"scheduled":$size,"unsent":$unsent,"httpErrors":${httpErrors.get()},"clientErrors":${clientErrors.get()}}"""
    }

    private fun sample(client: HttpClient, phase: Phase, times: LongArray?) {
        if (phase.size == 0) return
        val permits = Semaphore(concurrency)
        val done = CountDownLatch(phase.size)
        val start = System.nanoTime()
        for (index in 0 until phase.size) {
            val due = start + index * 1_000_000_000L / rate
            while (System.nanoTime() < due) {
                LockSupport.parkNanos(due - System.nanoTime())
                if (Thread.interrupted()) throw InterruptedException()
            }
            if (!permits.tryAcquire()) {
                phase.unsent++
                done.countDown()
                continue
            }
            client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                .orTimeout(timeout.toLong(), TimeUnit.SECONDS)
                .whenComplete { response, error ->
                    when {
                        error != null -> {
                            phase.clientErrors.incrementAndGet()
                            val cause = (error as? CompletionException)?.cause ?: error
                            phase.failure.compareAndSet(null, cause)
                        }
                        response.statusCode() !in 200..299 -> {
                            phase.httpErrors.incrementAndGet()
                            val status = response.statusCode()
                            phase.failure.compareAndSet(null, IllegalStateException("Workload returned HTTP $status"))
                        }
                        times != null -> times[index] = System.nanoTime() - due
                        else -> Unit
                    }
                    permits.release()
                    done.countDown()
                }
        }
        check(done.await(timeout.toLong() + 1, TimeUnit.SECONDS)) { "Timed out draining HTTP requests" }
    }
}

internal fun percentile(sortedNanos: LongArray, percent: Int, count: Int = sortedNanos.size): Double =
    sortedNanos[(count * percent - 1) / 100] / 1_000_000.0
