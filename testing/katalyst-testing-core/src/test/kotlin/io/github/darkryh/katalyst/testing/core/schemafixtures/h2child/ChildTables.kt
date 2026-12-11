package io.github.darkryh.katalyst.testing.core.schemafixtures.h2child

import io.github.darkryh.katalyst.core.persistence.SchemaTable
import io.github.darkryh.katalyst.testing.core.schemapolicy.PolicyWidgetsTable
import org.jetbrains.exposed.v1.core.Table

object PolicyChildrenTable : Table("policy_children"), SchemaTable {
    val widget = reference("widget_id", PolicyWidgetsTable)
}

object UnmanagedPolicyTable : Table("policy_unmanaged") {
    val id = integer("id")
    val missingColumn = varchar("missing_column", 40)
}
