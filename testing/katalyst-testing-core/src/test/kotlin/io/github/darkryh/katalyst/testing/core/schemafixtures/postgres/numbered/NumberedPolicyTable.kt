package io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.numbered

import io.github.darkryh.katalyst.core.persistence.SchemaTable
import io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.qualified.postgresPolicySchema
import org.jetbrains.exposed.v1.core.Sequence
import org.jetbrains.exposed.v1.core.Table

object NumberedPolicyTable : Table("$postgresPolicySchema.numbered"), SchemaTable {
    val id = long("id").autoIncrement(Sequence("$postgresPolicySchema.numbered_seq", startWith = 17))
}
