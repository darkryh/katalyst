package com.example.smoke.audit

import io.github.darkryh.katalyst.core.persistence.SchemaTable
import io.github.darkryh.katalyst.core.persistence.Table
import io.github.darkryh.katalyst.core.persistence.mapping
import io.github.darkryh.katalyst.repositories.CrudRepository
import io.github.darkryh.katalyst.repositories.Identifiable
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable

data class AuditEntry(override val id: Long? = null, val action: String) : Identifiable<Long>

private object AuditTable : LongIdTable("audits"), Table<Long, AuditEntry> {
    val action = varchar("action", 40)

    override val mapping = mapping<Long, AuditEntry> {
        generatedId(id, AuditEntry::id)
        field(action, AuditEntry::action)
        construct { AuditEntry(this[id], this[action]) }
    }
}

class AuditRepository : CrudRepository<Long, AuditEntry> {
    override val table: LongIdTable = AuditTable
}

class Markers {
    /** Only reflection reaches the field that holds this instance. */
    private companion object : LongIdTable("markers"), SchemaTable
}
