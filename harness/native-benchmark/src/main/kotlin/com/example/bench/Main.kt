package com.example.bench

import io.github.darkryh.katalyst.config.yaml.enableYamlConfiguration
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.persistence.SchemaTable
import io.github.darkryh.katalyst.database.SqlExecutor
import io.github.darkryh.katalyst.di.feature.enableServerTuning
import io.github.darkryh.katalyst.di.katalystApplication
import io.github.darkryh.katalyst.koin.KoinBeanEngine
import io.github.darkryh.katalyst.ktor.builder.katalystRouting
import io.github.darkryh.katalyst.ktor.extension.ktInject
import io.github.darkryh.katalyst.ktor.middleware.katalystMiddleware
import io.github.darkryh.katalyst.migrations.extensions.enableMigrations
import io.github.darkryh.katalyst.migrations.sql.SqlMigration
import io.github.darkryh.katalyst.scheduler.enableScheduler
import io.github.darkryh.katalyst.scheduler.extension.requireScheduler
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.Table
import kotlin.time.Duration.Companion.hours

@Serializable
data class Item(val id: Int, val name: String)

object Items : Table("items"), SchemaTable {
    val id = integer("id")
    val name = varchar("name", 32)
    override val primaryKey = PrimaryKey(id)
}

class Seed : SqlMigration() {
    override val id = "1_seed"
    override fun statements() = listOf(
        "CREATE TABLE items (id integer PRIMARY KEY, name varchar(32) NOT NULL)",
        "INSERT INTO items SELECT i, 'item-' || i FROM generate_series(1, 10000) i",
        "CREATE TABLE writes (value integer NOT NULL)",
    )
}

class Queries(private val sql: SqlExecutor) : Service {
    private val scheduler = requireScheduler()
    fun benchmarkJobs() = scheduler.jobs { fixedDelay("heartbeat", 1.hours) {} }

    suspend fun item() = transactionManager.transaction {
        sql.queryOne("SELECT id, name FROM items WHERE id = ?", listOf(42)) {
            Item(it.getInt(1), it.getString(2))
        }!!
    }

    suspend fun page() = transactionManager.transaction {
        sql.query("SELECT id, name FROM items WHERE id >= ? ORDER BY id LIMIT 20", listOf(42)) {
            Item(it.getInt(1), it.getString(2))
        }
    }

    suspend fun write() = transactionManager.transaction {
        check(sql.executeUpdate("INSERT INTO writes VALUES (?)", listOf(42)) == 1)
        Item(42, "written")
    }
}

fun Application.jsonSupport() = katalystMiddleware { install(ContentNegotiation) { json() } }

fun Route.routes() = katalystRouting {
    val small = Item(42, "ok")
    val large = Item(42, "x".repeat(8192))
    get("/json") { call.respond(small) }
    get("/large") { call.respond(large) }
    get("/id") { val db by call.ktInject<Queries>(); call.respond(db.item()) }
    get("/page") { val db by call.ktInject<Queries>(); call.respond(db.page()) }
    post("/write") { val db by call.ktInject<Queries>(); call.respond(db.write()) }
}

fun main(args: Array<String>) = katalystApplication(args) {
    engine(selectedEngine)
    beanEngine(KoinBeanEngine)
    features {
        enableYamlConfiguration()
        enableServerTuning()
        enableMigrations()
        enableScheduler()
    }
    database { fromConfiguration() }
    scanPackages("com.example.bench")
    schema { validateOnStartup() }
}
