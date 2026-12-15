package io.github.darkryh.katalyst.gradle

import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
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
        if (warmup > 0) sample(client, warmup)
        val samples = sample(client, duration).sortedArray()
        val p99 = percentile(samples, 99)
        val passed = limit == null || p99 <= limit
        report.parentFile.mkdirs()
        report.writeText(
            """{"requests":${samples.size},"requestsPerSecond":$rate,"p50Millis":${percentile(samples, 50)},""" +
                """"p95Millis":${percentile(samples, 95)},"p99Millis":$p99,"passed":$passed}""",
        )
        check(passed) { "p99 was $p99 ms, above $limit ms. See $report" }
    }

    private fun sample(client: HttpClient, seconds: Int): LongArray {
        val times = LongArray(rate * seconds)
        val permits = Semaphore(concurrency)
        val done = CountDownLatch(times.size)
        val failure = AtomicReference<Throwable>()
        val start = System.nanoTime()
        for (index in times.indices) {
            val due = start + index * 1_000_000_000L / rate
            while (System.nanoTime() < due) {
                LockSupport.parkNanos(due - System.nanoTime())
                if (Thread.interrupted()) throw InterruptedException()
            }
            failure.get()?.let { throw it }
            check(permits.tryAcquire()) { "Load exceeded $concurrency outstanding requests at $rate requests/s" }
            client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                .orTimeout(timeout.toLong(), TimeUnit.SECONDS)
                .whenComplete { response, error ->
                    times[index] = System.nanoTime() - due
                    if (error != null) failure.compareAndSet(null, error)
                    else if (response.statusCode() !in 200..299) {
                        failure.compareAndSet(null, IllegalStateException("Workload returned HTTP ${response.statusCode()}"))
                    }
                    permits.release()
                    done.countDown()
                }
        }
        check(done.await(timeout.toLong() + 1, TimeUnit.SECONDS)) { "Timed out draining HTTP requests" }
        failure.get()?.let { throw it }
        return times
    }
}

internal fun percentile(sortedNanos: LongArray, percent: Int): Double =
    sortedNanos[(sortedNanos.size * percent - 1) / 100] / 1_000_000.0
