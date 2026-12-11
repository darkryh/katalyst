package io.github.darkryh.katalyst.testing.core.schemafixtures.h2wide

import io.github.darkryh.katalyst.core.persistence.SchemaTable
import org.jetbrains.exposed.v1.core.Table

private object WidePolicyTable : Table("wide"), SchemaTable {
    val id = integer("id")
    val addedColumns = (1..53).map { integer("missing_$it") }
}
