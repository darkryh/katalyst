package io.github.darkryh.katalyst.testing.core.schemafixtures.mysqlfamily.expanded

import io.github.darkryh.katalyst.core.persistence.SchemaTable
import io.github.darkryh.katalyst.testing.core.schemafixtures.mysqlfamily.Widgets

object ExpandedWidgets : Widgets(), SchemaTable {
    val note = varchar("note", 32).nullable()
}
