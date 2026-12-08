package io.github.darkryh.katalyst.events.bus.jmh

import io.github.darkryh.katalyst.events.bus.deduplication.InMemoryEventDeduplicationStore
import kotlinx.coroutines.runBlocking
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.openjdk.jmh.annotations.Threads

/**
 * Real JMH microbenchmarks for the dedup-store hot paths (Phase 4). Run with
 * `./gradlew :katalyst-events-bus:jmh`. Unlike the test-tagged `MicroBench` smoke benchmarks, JMH
 * provides forked JVMs, warmup/measurement separation and statistically rigorous output — use these
 * numbers for tracking regressions over time.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
open class DedupStoreJmhBenchmark {

    private lateinit var store: InMemoryEventDeduplicationStore
    private val counter = AtomicLong()

    @Setup(Level.Iteration)
    fun setup() {
        store = InMemoryEventDeduplicationStore(maxEntries = 10_000)
        counter.set(0)
        // Pre-populate for the lookup benchmark.
        runBlocking { repeat(10_000) { i -> store.markAsPublished("seed-$i") } }
    }

    @Benchmark
    fun markAsPublished(): Unit = runBlocking {
        store.markAsPublished("e-${counter.getAndIncrement()}")
    }

    @Benchmark
    @Threads(4)
    fun contendedAtCapacity(): Unit = runBlocking {
        store.markAsPublished("contended-${counter.getAndIncrement()}")
    }

    @Benchmark
    fun isEventPublishedHit(): Boolean = runBlocking {
        store.isEventPublished("seed-${counter.getAndIncrement() % 10_000}")
    }
}
