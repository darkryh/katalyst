package com.example.smoke

import io.github.darkryh.katalyst.config.provider.ConfigPrefix
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.persistence.Table
import io.github.darkryh.katalyst.core.persistence.mapping
import io.github.darkryh.katalyst.database.SqlExecutor
import io.github.darkryh.katalyst.events.DomainEvent
import io.github.darkryh.katalyst.events.EventHandler
import io.github.darkryh.katalyst.events.bus.EventBus
import io.github.darkryh.katalyst.migrations.sql.SqlMigration
import io.github.darkryh.katalyst.repositories.CrudRepository
import io.github.darkryh.katalyst.repositories.Identifiable
import io.github.darkryh.katalyst.scheduler.extension.requireScheduler
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

@Serializable
enum class Level { LOW, HIGH }

@ConfigPrefix("notification")
data class NotificationConfig(val baseUrl: String, val level: Level, val retries: Int = 3)

private object Counters {
    val events = AtomicInteger()
    val nested = AtomicInteger()
    val jobs = AtomicInteger()
    val hidden = AtomicInteger()
}

internal class InternalClock(val zone: String = "UTC") : Service

private class HiddenService(val clock: InternalClock, size: Int = 7) : Service {
    private val scheduler = requireScheduler()

    init { Counters.hidden.set(size) }

    fun hiddenJobs() = scheduler.jobs {
        fixedDelay("hidden", 1.seconds) { Counters.jobs.incrementAndGet() }
    }
}

data class WidgetCreated(val id: Long) : DomainEvent
data class WidgetAudited(val id: Long) : DomainEvent

internal class CreatedHandler(private val bus: EventBus) : EventHandler<WidgetCreated> {
    override val eventType = WidgetCreated::class

    override suspend fun handle(event: WidgetCreated) {
        Counters.events.incrementAndGet()
        bus.publish(WidgetAudited(event.id))
    }
}

internal class AuditHandler : EventHandler<WidgetAudited> {
    override val eventType = WidgetAudited::class

    override suspend fun handle(event: WidgetAudited) {
        check(event.id > 0)
        Counters.nested.incrementAndGet()
    }
}

data class Part(override val id: Long? = null, val widget: Long, val label: String) : Identifiable<Long>

object PartsTable : LongIdTable("parts"), Table<Long, Part> {
    val widget = reference("widget_id", WidgetsTable)
    val parent = optReference("parent_id", WidgetsTable)
    val label = varchar("label", 40)
    val level = enumerationByName("part_level", 10, Level::class).default(Level.LOW)

    override val mapping = mapping<Long, Part> {
        generatedId(id, Part::id)
        field(label, Part::label)
        reference(widget, Part::widget)
        construct { Part(this[id], this[widget], this[label]) }
    }
}

internal class PartRepository : CrudRepository<Long, Part> {
    override val table: LongIdTable = PartsTable
}

class V1Seed : SqlMigration() {
    override val id = "1_seed"
    override val description = "seed"
    override fun statements() = listOf("CREATE TABLE IF NOT EXISTS seeded (id INT)")
}

@Serializable
data class RichResult(
    val base: String, val level: Level, val retries: Int, val hidden: Int, val events: Int,
    val nested: Int, val jobs: Int, val parts: Int, val zone: String,
)

internal class RichProbe(
    private val parts: PartRepository,
    private val widgets: WidgetRepository,
    private val bus: EventBus,
    private val sql: SqlExecutor,
    private val clock: InternalClock,
    private val cfg: NotificationConfig,
) : Service {
    suspend fun run(): RichResult {
        val count = transactionManager.transaction {
            val id = widgets.save(Widget(name = "w")).id!!
            val part = parts.save(Part(widget = id, label = "p"))
            check(parts.findById(part.id!!) == part)
            check(sql.queryOne("SELECT COUNT(*) FROM seeded") { it.getInt(1) } == 0)
            check(sql.queryOne("SELECT part_level FROM parts WHERE id = ? AND parent_id IS NULL", listOf(part.id)) {
                it.getString(1)
            } == Level.LOW.name)
            bus.publish(WidgetCreated(id))
            parts.findAll().size
        }
        return RichResult(
            cfg.baseUrl, cfg.level, cfg.retries, Counters.hidden.get(), Counters.events.get(),
            Counters.nested.get(), Counters.jobs.get(), count, clock.zone,
        )
    }
}
