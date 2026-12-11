package io.github.darkryh.katalyst.aotschematest.invaliddual

import io.github.darkryh.katalyst.core.persistence.EntityMapping
import io.github.darkryh.katalyst.core.persistence.SchemaTable
import io.github.darkryh.katalyst.core.persistence.Table
import io.github.darkryh.katalyst.repositories.Identifiable

class Row(override val id: Long) : Identifiable<Long>

/** Shared with the IntelliJ plugin tests: a concrete class carrying both table markers is invalid. */
class DualMarkedTable : Table<Long, Row>, SchemaTable {
    override val mapping: EntityMapping<Long, Row> get() = error("fixture only")
}
