package multimodule.core

import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.persistence.Table
import io.github.darkryh.katalyst.core.persistence.mapping
import io.github.darkryh.katalyst.repositories.CrudRepository
import io.github.darkryh.katalyst.repositories.Identifiable
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable

data class Widget(override val id: Long? = null, val name: String) : Identifiable<Long>

object WidgetsTable : LongIdTable("widgets"), Table<Long, Widget> {
    val name = varchar("name", 120)

    override val mapping = mapping<Long, Widget> {
        generatedId(id, Widget::id)
        field(name, Widget::name)
        construct { Widget(id = this[id], name = this[name]) }
    }
}

class WidgetRepository : CrudRepository<Long, Widget> {
    override val table: LongIdTable = WidgetsTable
}

class WidgetService(private val repository: WidgetRepository) : Service {
    suspend fun create(name: String): Long = transactionManager.transaction {
        checkNotNull(repository.save(Widget(name = name)).id)
    }

    suspend fun names(): Set<String> = transactionManager.transaction {
        repository.findAll().map { it.name }.toSet()
    }
}
