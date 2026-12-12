package io.github.darkryh.katalyst.testing.core.schemafixtures.mysqlfamily

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.greater

abstract class Widgets : Table("dialect_widgets") {
    val id = integer("id").autoIncrement()
    val name = varchar("name", 64)
    val active = bool("active").default(true)
    val stock = uinteger("stock").default(1u).check("nonzero_stock") { it greater 0u }
    override val primaryKey = PrimaryKey(id)
}
