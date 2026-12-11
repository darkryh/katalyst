package io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.qualified

import io.github.darkryh.katalyst.core.persistence.SchemaTable
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import java.util.UUID

internal val postgresPolicySchema = "policy_${UUID.randomUUID().toString().take(8)}"

object QualifiedPolicyTable : LongIdTable("$postgresPolicySchema.t"), SchemaTable {
    val note = varchar("note", 64).nullable().index("idx_t_note")
}
