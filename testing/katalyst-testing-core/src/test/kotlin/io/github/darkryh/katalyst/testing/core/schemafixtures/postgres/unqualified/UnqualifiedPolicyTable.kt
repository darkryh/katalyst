package io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.unqualified

import io.github.darkryh.katalyst.core.persistence.SchemaTable
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable

object UnqualifiedPolicyTable : LongIdTable("u"), SchemaTable
