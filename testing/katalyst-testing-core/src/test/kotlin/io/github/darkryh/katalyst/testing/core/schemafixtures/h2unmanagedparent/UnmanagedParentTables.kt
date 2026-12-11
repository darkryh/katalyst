package io.github.darkryh.katalyst.testing.core.schemafixtures.h2unmanagedparent

import io.github.darkryh.katalyst.core.persistence.SchemaTable
import org.jetbrains.exposed.v1.core.Table

/** Deliberately not a SchemaTable: Katalyst must treat it as a prerequisite, never create it. */
object UnmarkedParentTable : Table("unmarked_parent") {
    val id = integer("id")
    override val primaryKey = PrimaryKey(id)
}

object ChildOfUnmarkedParentTable : Table("child_of_unmarked"), SchemaTable {
    val parent = reference("parent_id", UnmarkedParentTable.id)
}
