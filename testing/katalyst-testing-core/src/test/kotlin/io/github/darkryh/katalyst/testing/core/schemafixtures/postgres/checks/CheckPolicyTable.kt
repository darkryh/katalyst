package io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.checks

import io.github.darkryh.katalyst.core.persistence.SchemaTable
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.between
import org.jetbrains.exposed.v1.core.castTo
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import java.util.UUID

internal val checkPolicySchema = "checks_${UUID.randomUUID().toString().replace("-", "").take(12)}"
internal val longCheckName = "ascii_${"a".repeat(70)}"
internal val unicodeCheckName = "multibyte_${"é".repeat(40)}"
internal val storedUnicodeCheckName = "multibyte_${"é".repeat(26)}"

object CheckPolicyTable : Table("$checkPolicySchema.capacity"), SchemaTable {
    val lower = integer("low")
    val upper = integer("high").default(10)
    val category = varchar("category", 20)
    val byteValue = byte("byte_value")
    val unsigned = ubyte("unsigned_value")
    val ordinal = enumeration<Category>("ordinal")

    init {
        check("capacity_order") { lower lessEq upper }
        check("allowed_category") { category inList listOf("O'Reilly", "blue", "green") }
        check("nested_bounds") {
            ((lower.between(1, 5)) and (upper greater 5)) or
                ((lower eq 0) and (category.castTo(TextColumnType()) eq "blue"))
        }
        check(longCheckName) { upper greater 0 }
        check(unicodeCheckName) { lower greater -1 }
    }

    enum class Category { BLUE, GREEN }
}
