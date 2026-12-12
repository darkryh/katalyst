package com.example.smoke

import com.example.smoke.audit.AuditEntry
import com.example.smoke.audit.AuditRepository
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.database.SqlExecutor
import io.github.darkryh.katalyst.ktor.builder.katalystRouting
import io.github.darkryh.katalyst.ktor.extension.ktInject
import io.github.darkryh.katalyst.scheduler.extension.requireScheduler
import io.github.darkryh.katalyst.scheduler.job.SchedulerJobHandle
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.hours

// One declaration per JVM access shape the linker treats differently.

/** A private constructor whose Kotlin default bridge the package can call. */
class Greeter private constructor(clock: InternalClock, greeting: String = "hello") : Service {
    val text = "$greeting ${clock.zone}"
}

/** A constructor that only reflection reaches, with a private property that only reflection sets. */
class Vault private constructor(private val clock: InternalClock) : Service {
    private var transactions: DatabaseTransactionManager? = null

    fun open() = "${clock.zone} ${transactions != null}"
}

@JvmInline
internal value class Region(private val clock: InternalClock) : Service {
    fun name() = "region ${clock.zone}"
}

private object SuspendLabel {
    @Volatile
    var value: String? = null
}

private class SuspendingJobs(private val region: Region) : Service {
    private val scheduler = requireScheduler()

    suspend fun jobs(label: String = "kept", region: Region? = null): SchedulerJobHandle {
        delay(1)
        SuspendLabel.value = "$label ${region == this.region}"
        return scheduler.jobs { fixedDelay("suspending", 1.hours) { } }
    }
}

@Serializable
data class ShapesResult(
    val greeter: String, val vault: String, val region: String, val job: String?, val audits: List<String>, val marker: Int,
)

internal class ShapesProbe(
    private val greeter: Greeter, private val vault: Vault, private val region: Region,
    private val audits: AuditRepository, private val sql: SqlExecutor,
) : Service {
    suspend fun run(): ShapesResult = transactionManager.transaction {
        audits.save(AuditEntry(action = "read"))
        ShapesResult(greeter.text, vault.open(), region.name(), SuspendLabel.value, audits.findAll().map { it.action },
            sql.queryOne("SELECT COUNT(*) FROM markers") { it.getInt(1) }!!)
    }
}

@Suppress("unused")
private fun Route.shapeRoutes(region: Region, path: String = "/shapes") = katalystRouting {
    get(path) {
        val probe by call.ktInject<ShapesProbe>()
        call.respond(probe.run())
    }
    get("/region") { call.respond(WidgetResponse(2, region.name())) }
}

@Suppress("unused")
private fun Route.hiddenRoutes(greeter: Greeter) = katalystRouting {
    get("/hidden") { call.respond(WidgetResponse(3, greeter.text)) }
}
