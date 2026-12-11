package io.github.darkryh.katalyst.aotschematest.invalidclass

import io.github.darkryh.katalyst.core.persistence.SchemaTable
import org.jetbrains.exposed.v1.core.Table

class InvalidSchemaTable : Table("invalid_schema_table"), SchemaTable
