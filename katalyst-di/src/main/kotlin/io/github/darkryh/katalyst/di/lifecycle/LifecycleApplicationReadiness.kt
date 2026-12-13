package io.github.darkryh.katalyst.di.lifecycle

import io.github.darkryh.katalyst.config.provider.ConfigAot
import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.core.di.getAll
import io.github.darkryh.katalyst.core.di.getOrNull
import io.github.darkryh.katalyst.core.lifecycle.ApplicationReadiness
import io.github.darkryh.katalyst.core.lifecycle.ReadinessCheck
import io.github.darkryh.katalyst.core.lifecycle.ReadinessFailure
import io.github.darkryh.katalyst.core.lifecycle.ReadinessReport
import io.github.darkryh.katalyst.core.lifecycle.ReadinessResult
import io.github.darkryh.katalyst.core.lifecycle.ReadinessState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicReference

internal data class ReadinessConfig(val checkTimeoutMs: Long = 1_000) {
    init {
        require(checkTimeoutMs > 0) { "$KEY must be positive" }
    }

    companion object {
        private const val KEY = "readiness.check-timeout-ms"
        private const val TYPE = "ReadinessConfig"

        /** The steps of a generated binder: the linker sees only the application's configuration classes. */
        @OptIn(KatalystInternalApi::class)
        fun bind(provider: ConfigProvider): ReadinessConfig = ConfigAot.withBindingPhase(provider) {
            val raw = ConfigAot.read(provider, KEY, TYPE, "checkTimeoutMs", optional = true, nullable = false)
            val timeout = ConfigAot.long(raw, KEY)
            try {
                if (timeout === ConfigAot.SKIPPED) ReadinessConfig() else ReadinessConfig(timeout as Long)
            } catch (failure: IllegalArgumentException) {
                throw ConfigAot.invalid(TYPE, failure)
            }
        }
    }
}

internal class LifecycleApplicationReadiness : ApplicationReadiness {
    private data class Snapshot(
        val state: ReadinessState,
        val checks: List<ReadinessCheck> = emptyList(),
        val config: ReadinessConfig = ReadinessConfig(),
    )

    private val lifecycle = AtomicReference(Snapshot(ReadinessState.STARTING))

    override val state: ReadinessState
        get() = lifecycle.get().state

    fun configure(config: ReadinessConfig) {
        lifecycle.updateAndGet { it.copy(config = config) }
    }

    fun markReady(container: KatalystContainer) {
        val starting = lifecycle.get()
        if (starting.state != ReadinessState.STARTING) return
        val checks = container.getAll<ReadinessCheck>().sortedBy { it.javaClass.name }
        lifecycle.compareAndSet(starting, starting.copy(state = ReadinessState.READY, checks = checks))
    }

    fun markStopping() {
        lifecycle.set(Snapshot(ReadinessState.STOPPING))
    }

    override suspend fun check(): ReadinessReport {
        val snapshot = lifecycle.get()
        if (snapshot.state != ReadinessState.READY) return ReadinessReport(snapshot.state)

        val failures = coroutineScope {
            snapshot.checks.map { check ->
                async(Dispatchers.Default) { evaluate(check, snapshot.config.checkTimeoutMs) }
            }.awaitAll().filterNotNull()
        }
        // Shutdown can begin while a probe is suspended. An in-flight success cannot restore readiness.
        return ReadinessReport(state, failures)
    }

    private suspend fun evaluate(check: ReadinessCheck, timeoutMs: Long): ReadinessFailure? {
        val name = check.javaClass.name
        return try {
            when (val result = withTimeoutOrNull(timeoutMs) { check.check() }) {
                ReadinessResult.Ready -> null
                is ReadinessResult.NotReady -> ReadinessFailure(name, result.reason)
                null -> ReadinessFailure(name, "Timed out after $timeoutMs ms")
            }
        } catch (error: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn("Readiness check {} failed", name, error)
            val errorType = error.javaClass.simpleName.ifEmpty { error.javaClass.name }
            ReadinessFailure(name, "Check threw $errorType")
        }
    }

    private companion object {
        val logger = LoggerFactory.getLogger(LifecycleApplicationReadiness::class.java)
    }
}

internal fun KatalystContainer.lifecycleReadiness(): LifecycleApplicationReadiness? =
    getOrNull<ApplicationReadiness>() as? LifecycleApplicationReadiness
