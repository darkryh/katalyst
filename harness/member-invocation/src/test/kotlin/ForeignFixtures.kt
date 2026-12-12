package member.foreign

import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.core.persistence.EntityMapping
import io.github.darkryh.katalyst.core.persistence.Table
import io.github.darkryh.katalyst.repositories.Identifiable
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import org.jetbrains.exposed.v1.core.Table as ExposedTable

/** The injectable accessors are protected in a package other than the component's. */
abstract class ForeignBase : Component, member.fixtures.Managed {
    protected var transactions: DatabaseTransactionManager? = null
    override fun manager() = transactions
}

class ForeignEntity(override val id: Long?) : Identifiable<Long>

private class FileClassTable : ExposedTable("file_class"), Table<Long, ForeignEntity> {
    override val mapping: EntityMapping<Long, ForeignEntity> get() = error("not needed")
}

class HiddenConstructorTable private constructor() : ExposedTable("hidden_constructor"), Table<Long, ForeignEntity> {
    override val mapping: EntityMapping<Long, ForeignEntity> get() = error("not needed")
}
