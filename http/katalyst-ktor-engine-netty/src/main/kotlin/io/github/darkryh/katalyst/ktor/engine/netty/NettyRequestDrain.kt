package io.github.darkryh.katalyst.ktor.engine.netty

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.server.response.respond
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Drains admitted requests before Netty closes its event loops. */
internal class NettyRequestDrain(gracePeriodMillis: Long) {
    private val graceNanos = TimeUnit.MILLISECONDS.toNanos(gracePeriodMillis)
    private val lock = ReentrantLock()
    private val drained = lock.newCondition()
    private var accepting = true
    private var inFlight = 0

    fun install(application: Application) {
        application.intercept(ApplicationCallPipeline.Setup) {
            if (!enter()) {
                call.respond(HttpStatusCode.ServiceUnavailable)
                finish()
                return@intercept
            }

            try {
                proceed()
            } finally {
                // A handler can finish before the I/O thread flushes its response. Joining
                // here could block that write, so release admission on completion instead.
                val write = (call as? NettyApplicationCall)?.responseWriteJob
                if (write == null || write.isCompleted) leave()
                else write.invokeOnCompletion { leave() }
            }
        }
    }

    fun stopAcceptingAndDrain() = lock.withLock {
        accepting = false
        var remaining = graceNanos
        try {
            while (inFlight > 0 && remaining > 0) remaining = drained.awaitNanos(remaining)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun enter(): Boolean = lock.withLock {
        if (!accepting) return false
        inFlight++
        true
    }

    private fun leave() = lock.withLock {
        inFlight--
        if (!accepting && inFlight == 0) drained.signalAll()
    }
}
