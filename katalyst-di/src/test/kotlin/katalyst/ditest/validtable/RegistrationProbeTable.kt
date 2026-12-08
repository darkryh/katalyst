package katalyst.ditest.validtable

import io.github.darkryh.katalyst.core.persistence.EntityMapping
import io.github.darkryh.katalyst.core.persistence.Table
import katalyst.ditest.tables.ExplodingTableEntity
import org.jetbrains.exposed.v1.core.Table as ExposedTable

object RegistrationProbeTable : ExposedTable("registration_probe"), Table<Long, ExplodingTableEntity> {
    override val mapping: EntityMapping<Long, ExplodingTableEntity>
        get() = error("mapping is not needed for discovery")
}

/** An abstract base is a normal table declaration and is skipped. */
abstract class AbstractBaseTable : ExposedTable("abstract_base"), Table<Long, ExplodingTableEntity>
