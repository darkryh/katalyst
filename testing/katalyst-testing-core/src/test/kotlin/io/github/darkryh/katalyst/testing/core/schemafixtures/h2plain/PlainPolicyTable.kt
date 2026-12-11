package io.github.darkryh.katalyst.testing.core.schemafixtures.h2plain

import io.github.darkryh.katalyst.core.persistence.SchemaTable
import org.jetbrains.exposed.v1.core.Table

class PlainPolicyFixture {
    companion object PlainPolicyTable : Table("policy.plain"), SchemaTable {
        val id = integer("id")
        val note = varchar("note", 40).nullable()
    }
}
