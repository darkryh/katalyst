package io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.child

import io.github.darkryh.katalyst.core.persistence.SchemaTable
import io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.qualified.postgresPolicySchema
import io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.qualified.QualifiedPolicyTable
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table

object CascadePolicyTable : Table("$postgresPolicySchema.child"), SchemaTable {
    val parent = reference("parent_id", QualifiedPolicyTable, onDelete = ReferenceOption.CASCADE, fkName = "child_parent")
}
