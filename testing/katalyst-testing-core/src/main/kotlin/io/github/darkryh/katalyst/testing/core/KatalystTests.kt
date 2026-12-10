package io.github.darkryh.katalyst.testing.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Builds an environment, runs the suspending test block with a real-time [timeout], and closes
 * the environment even if the test block fails or times out.
 */
fun katalystTest(
    configure: KatalystTestEnvironmentBuilder.() -> Unit,
    timeout: Duration = 60.seconds,
    block: suspend KatalystTestEnvironment.() -> Unit,
) {
    katalystTestEnvironment(configure).use { it.runTest(timeout, block) }
}

/**
 * Runs a suspending test block on [Dispatchers.Default] with a real-time [timeout].
 * The caller manages the lifetime of this environment.
 */
fun KatalystTestEnvironment.runTest(
    timeout: Duration = 60.seconds,
    block: suspend KatalystTestEnvironment.() -> Unit,
) {
    runBlocking(Dispatchers.Default) {
        withTimeout(timeout) { block(this@runTest) }
    }
}

/**
 * Runs [block] for each index from zero until [times] on a dedicated pool of [times] threads.
 * All invocations start from a shared gate. Results include each invocation's success or failure
 * in index order. The worker pool is closed when the invocations finish.
 *
 * @throws IllegalArgumentException if [times] is less than one.
 */
suspend fun <T> KatalystTestEnvironment.concurrently(
    times: Int,
    block: suspend (index: Int) -> T,
): List<Result<T>> {
    require(times > 0) { "times must be greater than zero" }

    return Executors.newFixedThreadPool(times).asCoroutineDispatcher().use { dispatcher ->
        coroutineScope {
            val remaining = AtomicInteger(times)
            val start = CompletableDeferred<Unit>()
            List(times) { index ->
                async(dispatcher) {
                    if (remaining.decrementAndGet() == 0) start.complete(Unit)
                    start.await()
                    runCatching { block(index) }
                }
            }.awaitAll()
        }
    }
}
