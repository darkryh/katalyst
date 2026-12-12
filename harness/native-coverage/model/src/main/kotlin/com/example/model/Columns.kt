@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.example.model

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.core.statements.api.ExposedBlob
import org.jetbrains.exposed.v1.javatime.date
import org.jetbrains.exposed.v1.javatime.datetime
import org.jetbrains.exposed.v1.javatime.duration
import org.jetbrains.exposed.v1.javatime.time
import org.jetbrains.exposed.v1.javatime.timestamp
import org.jetbrains.exposed.v1.javatime.timestampWithTimeZone
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.json.json
import org.jetbrains.exposed.v1.json.jsonb
import org.postgresql.util.PGobject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.uuid.Uuid

data class Money(val cents: Long)

/** The shape Exposed documents for a user type: constructor properties that it reads back when it copies the type. */
class MoneyColumnType(val currency: String, val scale: Int = 2) : ColumnType<Money>() {
    override fun sqlType() = "BIGINT"
    override fun valueFromDB(value: Any) = Money((value as Number).toLong())
    override fun notNullValueToDB(value: Money): Any = value.cents
}

/** Every column that a foreign key can point at. Exposed copies the column type by reflection for each one. */
object Keys : Table("coverage_keys") {
    val byte = byte("c_byte").uniqueIndex()
    val ubyte = ubyte("c_ubyte").uniqueIndex()
    val short = short("c_short").uniqueIndex()
    val ushort = ushort("c_ushort").uniqueIndex()
    val int = integer("c_int").uniqueIndex()
    val uint = uinteger("c_uint").uniqueIndex()
    val long = long("c_long").uniqueIndex()
    val ulong = ulong("c_ulong").uniqueIndex()
    val float = float("c_float").uniqueIndex()
    val double = double("c_double").uniqueIndex()
    val decimal = decimal("c_decimal", 12, 3).uniqueIndex()
    val letter = char("c_char").uniqueIndex()
    val code = char("c_code", 4).uniqueIndex()
    val name = varchar("c_varchar", 40).uniqueIndex()
    val text = text("c_text").uniqueIndex()
    val medium = mediumText("c_medium").uniqueIndex()
    val large = largeText("c_large").uniqueIndex()
    val bytes = binary("c_binary").uniqueIndex()
    val sized = binary("c_sized", 8).uniqueIndex()
    val uuid = uuid("c_uuid").uniqueIndex()
    val javaUuid = javaUUID("c_java_uuid").uniqueIndex()
    val flag = bool("c_bool").uniqueIndex()
    val mood = enumeration<Mood>("c_enum").uniqueIndex()
    val moodName = enumerationByName<Mood>("c_enum_name", 8).uniqueIndex()
    val moodNative = customEnumeration("c_enum_native", "coverage_mood", { Mood.valueOf(it as String) }, {
        PGobject().apply { type = "coverage_mood"; value = it.name }
    }).uniqueIndex()
    val date = date("c_date").uniqueIndex()
    val datetime = datetime("c_datetime").uniqueIndex()
    val time = time("c_time").uniqueIndex()
    val timestamp = timestamp("c_timestamp").uniqueIndex()
    val offset = timestampWithTimeZone("c_offset").uniqueIndex()
    val duration = duration("c_duration").uniqueIndex()
    val numbers = array<Int>("c_array").uniqueIndex()
    val price = registerColumn("c_money", MoneyColumnType("EUR")).uniqueIndex()
    val label = varchar("c_label", 20).transform({ Code(it) }, { it.text }).uniqueIndex()
}

object Links : Table("coverage_links") {
    val all: List<Column<*>> = Keys.columns.map { link(it, optional = false) }
    val optional: List<Column<*>> = Keys.columns.map { link(it, optional = true) }

    @Suppress("UNCHECKED_CAST")
    private fun link(column: Column<*>, optional: Boolean): Column<*> {
        column as Column<Any>
        return if (optional) optReference("o${column.name}", column) else reference("r${column.name}", column)
    }
}

/** Column types that cannot be a foreign key target. */
object Extras : Table("coverage_extras") {
    val id = integer("id").autoIncrement()
    val blob = blob("c_blob")
    val json = json<Page<Item>>("c_json", wireJson)
    val payload = jsonb<Item>("c_jsonb", wireJson)
    val texts = array<String>("c_texts")
    val grid = array<Int, List<List<Int>>>("c_grid", dimensions = 2)
    val uuids = array<Uuid>("c_uuids")
    val missing = integer("c_null").nullable()
    override val primaryKey = PrimaryKey(id)
}

/** Writes and reads every column type in the current transaction and returns what came back. PostgreSQL only. */
fun columnRoundTrip(): Map<String, String> {
    val transaction = TransactionManager.current()
    transaction.exec("CREATE TYPE coverage_mood AS ENUM ('CALM', 'LOUD')")
    SchemaUtils.create(Keys, Links, Extras)
    val now = Instant.parse("2026-01-02T03:04:05.123456Z")
    val values: List<Pair<Column<*>, Any>> = with(Keys) {
        listOf(
            byte to 1.toByte(), ubyte to 200.toUByte(), short to 2.toShort(), ushort to 60_000.toUShort(),
            int to 3, uint to 4_000_000_000.toUInt(), long to 4L, ulong to 5.toULong(), float to 1.5f, double to 2.5,
            decimal to "12.345".toBigDecimal(), letter to 'x', code to "abcd", name to "name", text to "text",
            medium to "medium", large to "large", bytes to byteArrayOf(1, 2), sized to byteArrayOf(3, 4),
            uuid to Uuid.parse("00000000-0000-0000-0000-000000000001"), javaUuid to UUID(0, 2), flag to true,
            mood to Mood.LOUD, moodName to Mood.LOUD, moodNative to Mood.LOUD, date to LocalDate.of(2026, 1, 2),
            datetime to now.atOffset(ZoneOffset.UTC).toLocalDateTime(), time to LocalTime.of(3, 4, 5), timestamp to now,
            offset to now.atOffset(ZoneOffset.UTC), duration to Duration.ofSeconds(90), numbers to listOf(1, 2),
            price to Money(1999), label to Code("label"),
        )
    }
    check(values.map { it.first } == Keys.columns) { "A column has no value" }
    @Suppress("UNCHECKED_CAST")
    Keys.insert { row -> values.forEach { (column, value) -> row[column as Column<Any>] = value } }
    @Suppress("UNCHECKED_CAST")
    Links.insert { row ->
        for (columns in listOf(Links.all, Links.optional)) {
            columns.zip(values).forEach { (column, value) -> row[column as Column<Any>] = value.second }
        }
    }
    Extras.insert {
        it[blob] = ExposedBlob(byteArrayOf(9))
        it[json] = Page(listOf(Item(7)))
        it[payload] = Item(1, Mood.LOUD)
        it[texts] = listOf("a", "b")
        it[grid] = listOf(listOf(1, 2), listOf(3, 4))
        it[uuids] = listOf(Uuid.NIL)
    }
    return listOf(Keys, Links, Extras).flatMap { table ->
        val row = table.selectAll().single()
        table.columns.map { column -> column.name to plain(row[column]) }
    }.toMap()
}

private fun plain(value: Any?): String = when (value) {
    is ByteArray -> value.toList().toString()
    is ExposedBlob -> value.bytes.toList().toString()
    else -> value.toString()
}
