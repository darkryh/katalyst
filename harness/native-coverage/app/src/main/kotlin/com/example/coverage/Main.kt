package com.example.coverage

import com.example.model.AccountService
import com.example.model.wireJson
import io.github.darkryh.katalyst.config.provider.ConfigPrefix
import io.github.darkryh.katalyst.config.yaml.enableYamlConfiguration
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.lifecycle.ReadinessCheck
import io.github.darkryh.katalyst.core.lifecycle.ReadinessResult
import io.github.darkryh.katalyst.database.SqlExecutor
import io.github.darkryh.katalyst.di.feature.enableEvents
import io.github.darkryh.katalyst.di.feature.enableServerTuning
import io.github.darkryh.katalyst.di.katalystApplication
import io.github.darkryh.katalyst.events.DomainEvent
import io.github.darkryh.katalyst.events.EventHandler
import io.github.darkryh.katalyst.events.bus.EventBus
import io.github.darkryh.katalyst.koin.KoinBeanEngine
import io.github.darkryh.katalyst.ktor.builder.katalystReadiness
import io.github.darkryh.katalyst.ktor.builder.katalystRouting
import io.github.darkryh.katalyst.ktor.extension.ktInject
import io.github.darkryh.katalyst.ktor.middleware.katalystMiddleware
import io.github.darkryh.katalyst.migrations.KatalystMigration
import io.github.darkryh.katalyst.migrations.extensions.enableMigrations
import io.github.darkryh.katalyst.websockets.enableWebSockets
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.delay
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.insert
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import java.util.Locale

private val log = LoggerFactory.getLogger("coverage")

@ConfigPrefix("coverage")
data class CoverageConfig(
    val packaged: String, val profile: String, val external: String, val externalProfile: String,
    val commandLine: String, val variable: String, val tags: List<String>,
)

object Journal : Table("journal") {
    val step = varchar("step", 40)
}

class V1Journal : KatalystMigration {
    override val id = "1_journal"
    override fun up() { ensureSchema(Journal) }
}

data class Ordered(val fail: Boolean) : DomainEvent
data class Billed(val fail: Boolean) : DomainEvent

/** Runs before commit, writes in the publisher's transaction and publishes another event from there. */
internal class OrderedHandler(private val bus: EventBus) : EventHandler<Ordered> {
    override val eventType = Ordered::class
    override suspend fun handle(event: Ordered) {
        Journal.insert { it[step] = "ordered" }
        bus.publish(Billed(event.fail))
    }
}

internal class BilledHandler : EventHandler<Billed> {
    override val eventType = Billed::class
    override suspend fun handle(event: Billed) {
        Journal.insert { it[step] = "billed" }
        check(!event.fail) { "Billing failed" }
    }
}

internal class OrderService(private val bus: EventBus, private val sql: SqlExecutor) : Service {
    /** The committed steps after one order that works and one that fails in the nested handler. */
    suspend fun run(): List<String> {
        sql.executeUpdate("DELETE FROM journal")
        transactionManager.transaction { bus.publish(Ordered(fail = false)) }
        check(runCatching { transactionManager.transaction { bus.publish(Ordered(fail = true)) } }.isFailure)
        return sql.query("SELECT step FROM journal ORDER BY step DESC") { it.getString(1) }
    }
}

internal class DatabaseReadiness(private val sql: SqlExecutor) : ReadinessCheck {
    override suspend fun check() =
        if (sql.queryOne("SELECT 1") { it.getInt(1) } == 1) ReadinessResult.Ready else ReadinessResult.NotReady("no answer")
}

@Suppress("unused")
fun Application.http() = katalystMiddleware { install(ContentNegotiation) { json(wireJson) } }

@Suppress("unused")
fun Route.probes() = katalystReadiness()

@Suppress("unused")
fun Route.coverageRoutes() = katalystRouting {
    get("/accounts/{email}") {
        val accounts by call.ktInject<AccountService>()
        call.respondText(accounts.roundTrip(call.parameters["email"]!!))
    }
    get("/columns") { val accounts by call.ktInject<AccountService>(); call.respond(accounts.columns()) }
    get("/entities") { val accounts by call.ktInject<AccountService>(); call.respond(accounts.entities()) }
    get("/driver-types") { val accounts by call.ktInject<AccountService>(); call.respond(accounts.driverTypes()) }
    get("/driver-arrays") { val accounts by call.ktInject<AccountService>(); call.respond(accounts.driverArrays()) }
    get("/connection") { val accounts by call.ktInject<AccountService>(); call.respondText(accounts.connection()) }
    get("/locale") {
        val locale = Locale.getDefault(Locale.Category.FORMAT)
        val bundled = Locale.getAvailableLocales().any { it.language == locale.language }
        call.respondText("${locale.toLanguageTag()} bundled=$bundled")
    }
    get("/events") { val orders by call.ktInject<OrderService>(); call.respond(orders.run()) }
    get("/config") {
        val config by call.ktInject<CoverageConfig>()
        call.respond(with(config) { listOf(packaged, profile, external, externalProfile, commandLine, variable) + tags })
    }
    get("/transport") { call.respondText(transport()) }
    get("/protocol") { call.respondText(call.request.local.version) }
    get("/log") {
        MDC.put("request", "r1")
        log.warn("a warning {}", 1, IllegalStateException("outer", RuntimeException("cause")))
        MDC.clear()
        call.respondText("logged")
    }
    get("/slow") { delay(900); call.respondText("finished") }
}

fun main(args: Array<String>) = katalystApplication(args) {
    engine(selectedEngine)
    beanEngine(KoinBeanEngine)
    features {
        enableYamlConfiguration()
        enableServerTuning()
        enableEvents()
        enableMigrations()
        enableWebSockets()
    }
    database { fromConfiguration() }
    scanPackages("com.example")
    schema { createMissing() }
}
