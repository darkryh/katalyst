package io.github.darkryh.katalyst.testing.ktor.readiness.fixtures

import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.core.lifecycle.ReadinessCheck
import io.github.darkryh.katalyst.core.lifecycle.ReadinessResult
import io.github.darkryh.katalyst.ktor.builder.katalystReadiness
import io.ktor.server.routing.Route
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation

class CheckSignals : Component {
    val firstEntered = CompletableDeferred<Unit>()
    val secondEntered = CompletableDeferred<Unit>()

    @Volatile
    var passing = false

    @Volatile
    var testTimeout = false
}

class FirstCheck(private val signals: CheckSignals) : ReadinessCheck {
    override suspend fun check(): ReadinessResult {
        if (signals.passing) return ReadinessResult.Ready
        if (signals.testTimeout) awaitCancellation()
        signals.firstEntered.complete(Unit)
        signals.secondEntered.await()
        return ReadinessResult.NotReady("Replica says \"wait\"\nRetry shortly")
    }
}

class SecondCheck(private val signals: CheckSignals) : ReadinessCheck {
    override suspend fun check(): ReadinessResult {
        if (signals.passing) return ReadinessResult.Ready
        if (!signals.testTimeout) {
            signals.secondEntered.complete(Unit)
            signals.firstEntered.await()
        }
        error("internal failure detail")
    }
}

fun Route.probeRoutes() = katalystReadiness("/probe")
