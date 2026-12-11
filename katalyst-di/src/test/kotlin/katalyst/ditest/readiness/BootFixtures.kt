package katalyst.ditest.readiness

import io.github.darkryh.katalyst.core.lifecycle.ApplicationReadiness
import io.github.darkryh.katalyst.core.lifecycle.ReadinessCheck
import io.github.darkryh.katalyst.core.lifecycle.ReadinessReport
import io.github.darkryh.katalyst.core.lifecycle.ReadinessResult
import io.github.darkryh.katalyst.di.lifecycle.ReadyHook
import io.github.darkryh.katalyst.di.lifecycle.ShutdownHook
import io.github.darkryh.katalyst.di.lifecycle.StartupHook
import io.github.darkryh.katalyst.ktor.builder.katalystReadiness
import io.ktor.server.routing.Route
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicBoolean

class BootObservations(val failStartup: Boolean = false, val failReady: Boolean = false) {
    val startup = CompletableDeferred<ReadinessReport>()
    val duringReadyHook = CompletableDeferred<ReadinessReport>()
    val releaseReadyHook = CompletableDeferred<Unit>()
    val shutdown = CompletableDeferred<ReadinessReport>()
    val readiness = CompletableDeferred<ApplicationReadiness>()
    val checkEntered = CompletableDeferred<Unit>()
    val releaseCheck = CompletableDeferred<Unit>()

    val holdNextCheck = AtomicBoolean(false)
}

class ObserveLifecycle(
    private val readiness: ApplicationReadiness,
    private val observations: BootObservations,
) : StartupHook, ReadyHook, ShutdownHook {
    override suspend fun onStartup() {
        observations.readiness.complete(readiness)
        observations.startup.complete(readiness.check())
        check(!observations.failStartup) { "startup hook failed" }
    }

    override suspend fun onReady() {
        observations.duringReadyHook.complete(readiness.check())
        observations.releaseReadyHook.await()
        check(!observations.failReady) { "ready hook failed" }
    }

    override suspend fun onShutdown() {
        observations.shutdown.complete(readiness.check())
    }
}

class HeldCheck(private val observations: BootObservations) : ReadinessCheck {
    override suspend fun check(): ReadinessResult {
        if (observations.holdNextCheck.compareAndSet(true, false)) {
            observations.checkEntered.complete(Unit)
            observations.releaseCheck.await()
        }
        return ReadinessResult.Ready
    }
}

fun Route.readinessRoutes() = katalystReadiness()
