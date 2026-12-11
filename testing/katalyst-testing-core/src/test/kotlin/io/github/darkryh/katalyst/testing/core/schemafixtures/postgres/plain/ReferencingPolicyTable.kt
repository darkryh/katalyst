package io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.plain

import io.github.darkryh.katalyst.core.persistence.SchemaTable
import io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.qualified.postgresPolicySchema
import io.github.darkryh.katalyst.testing.core.schemapolicy.PolicyWidgetsTable
import org.jetbrains.exposed.v1.core.Table

object ReferencingPolicyTable : Table("$postgresPolicySchema.plain"), SchemaTable {
    val widget = reference("widget_id", PolicyWidgetsTable)
    val note = varchar("note", 64).nullable()
}
