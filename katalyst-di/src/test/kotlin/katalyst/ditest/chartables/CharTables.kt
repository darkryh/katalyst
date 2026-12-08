package katalyst.ditest.chartables

import io.github.darkryh.katalyst.core.persistence.EntityMapping
import io.github.darkryh.katalyst.core.persistence.Table
import io.github.darkryh.katalyst.repositories.Identifiable
import org.jetbrains.exposed.v1.core.Table as ExposedTable

/** Table-discovery fixtures; scanned only by AutoBindingRegistrarCharacterizationTest. */
class CharEntity(override val id: Long?) : Identifiable<Long>

/** A Kotlin object table: its INSTANCE is used. */
object CharObjectTable : ExposedTable("char_object"), Table<Long, CharEntity> {
    override val mapping: EntityMapping<Long, CharEntity>
        get() = error("not needed")
}

/** A plain class table: its no-arg constructor is called. */
class CharClassTable : ExposedTable("char_class"), Table<Long, CharEntity> {
    override val mapping: EntityMapping<Long, CharEntity>
        get() = error("not needed")
}

/** Abstract base: skipped, but its concrete child is still found. */
abstract class CharAbstractTable(name: String) : ExposedTable(name), Table<Long, CharEntity>

class CharChildOfAbstractTable : CharAbstractTable("char_child") {
    override val mapping: EntityMapping<Long, CharEntity>
        get() = error("not needed")
}

/** An Exposed table WITHOUT the Katalyst marker: never registered. */
object CharUnmarkedExposedTable : ExposedTable("char_unmarked")
