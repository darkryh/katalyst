package io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.uncompilable

import io.github.darkryh.katalyst.core.persistence.SchemaTable
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.greater

object UncompilableCheckTable : Table("uncompilable_check"), SchemaTable {
    val number = integer("number")

    init {
        check("invalid_check") {
            object : Op<Boolean>() {
                override fun toQueryBuilder(queryBuilder: QueryBuilder) {
                    queryBuilder.append("missing_column > 0")
                }
            }
        }
        check("number_positive") { number greater 0 }
    }
}
