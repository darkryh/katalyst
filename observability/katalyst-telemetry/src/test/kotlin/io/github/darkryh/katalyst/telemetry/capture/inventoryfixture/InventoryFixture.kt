package io.github.darkryh.katalyst.telemetry.capture.inventoryfixture

import io.github.darkryh.katalyst.config.provider.ConfigPrefix
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.persistence.Table
import io.github.darkryh.katalyst.core.persistence.mapping
import io.github.darkryh.katalyst.events.DomainEvent
import io.github.darkryh.katalyst.events.EventHandler
import io.github.darkryh.katalyst.events.bus.EventBus
import io.github.darkryh.katalyst.ktor.builder.katalystExceptionHandler
import io.github.darkryh.katalyst.ktor.builder.katalystRouting
import io.github.darkryh.katalyst.ktor.extension.ktInject
import io.github.darkryh.katalyst.migrations.sql.SqlMigration
import io.github.darkryh.katalyst.scheduler.extension.requireScheduler
import io.ktor.server.websocket.webSocket
import io.github.darkryh.katalyst.ktor.websocket.katalystWebSockets
import io.github.darkryh.katalyst.repositories.CrudRepository
import io.github.darkryh.katalyst.repositories.Identifiable
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable

@ConfigPrefix("widget")
data class WidgetConfig(val label: String)

data class Widget(override val id: Long? = null, val name: String) : Identifiable<Long>

object Widgets : LongIdTable("telemetry_widgets"), Table<Long, Widget> {
    val label = varchar("label", 100).uniqueIndex()

    override val mapping = mapping<Long, Widget> {
        generatedId(id, Widget::id)
        field(label, Widget::name)
        construct { Widget(this[id], this[label]) }
    }
}

class WidgetRepository : CrudRepository<Long, Widget> {
    override val table = Widgets
}

class WidgetVisited : DomainEvent

class WidgetHandler : EventHandler<WidgetVisited> {
    override val eventType = WidgetVisited::class
    override suspend fun handle(event: WidgetVisited) = Unit
}

class WidgetService(
    private val repository: WidgetRepository,
    private val eventBus: EventBus,
    private val config: WidgetConfig,
) : Service {
    private val scheduler = requireScheduler()

    fun scheduleAudit() = scheduler.jobs {
        cron(taskName = "widgets.audit", expression = "0 0 0 * * ?", tags = setOf("telemetry-test")) { }
    }

    suspend fun visit(id: Int): String = transaction {
        when (id) {
            1 -> {
                val widget = repository.save(Widget(name = config.label))
                repository.save(widget.copy(name = "updated"))
                eventBus.publish(WidgetVisited())
                check(repository.findById(checkNotNull(widget.id)) != null)
                "ok"
            }
            2 -> {
                check(repository.findById(-1) == null)
                throw UnknownWidget()
            }
            3 -> {
                repository.delete(1)
                "deleted"
            }
            4 -> {
                repository.save(Widget(name = "updated"))
                "duplicate"
            }

            else -> {
                repository.count()
                WidgetGate.entered.complete(Unit)
                WidgetGate.release.await()
                "released"
            }
        }
    }
}

object WidgetGate {
    var entered = CompletableDeferred<Unit>()
    var release = CompletableDeferred<Unit>()
}

class WidgetMigration : SqlMigration() {
    override val id: String = "1_widgets_inventory"
    override fun statements(): List<String> = listOf("SELECT 1")
}

class UnknownWidget : RuntimeException()

fun Application.widgetExceptions() = katalystExceptionHandler {
    exception<UnknownWidget> { call, _ -> call.respond(HttpStatusCode.UnprocessableEntity) }
}

fun Route.widgetRoutes() = katalystRouting {
    get("/internal/telemetry-test") { call.respondText("internal") }
    get("/widgets/{id}") {
        val service by call.ktInject<WidgetService>()
        call.respondText(service.visit(checkNotNull(call.parameters["id"]).toInt()))
    }
}

fun Route.widgetSocket() = katalystWebSockets {
    webSocket("/widgets/live") { incoming.receiveCatching() }
}
