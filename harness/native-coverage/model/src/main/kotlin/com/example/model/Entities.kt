package com.example.model

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.dao.id.CompositeID
import org.jetbrains.exposed.v1.core.dao.id.CompositeIdTable
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable
import org.jetbrains.exposed.v1.core.dao.id.java.UUIDTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.dao.CompositeEntity
import org.jetbrains.exposed.v1.dao.CompositeEntityClass
import org.jetbrains.exposed.v1.dao.IntEntity
import org.jetbrains.exposed.v1.dao.IntEntityClass
import org.jetbrains.exposed.v1.dao.UIntEntity
import org.jetbrains.exposed.v1.dao.UIntEntityClass
import org.jetbrains.exposed.v1.dao.entityCache
import org.jetbrains.exposed.v1.dao.java.UUIDEntity
import org.jetbrains.exposed.v1.dao.java.UUIDEntityClass
import org.jetbrains.exposed.v1.dao.with
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.SizedCollection
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.util.UUID

object Studios : UUIDTable("coverage_studios") {
    val name = varchar("name", 40)
}

object Films : IntIdTable("coverage_films") {
    val title = varchar("title", 40)
    val studio = reference("studio_id", Studios)
    val sequelTo = optReference("sequel_id", Films)
}

object Tags : UIntIdTable("coverage_tags") {
    val name = varchar("name", 40)
}

object FilmTags : Table("coverage_film_tags") {
    val film = reference("film_id", Films)
    val tag = reference("tag_id", Tags)
    override val primaryKey = PrimaryKey(film, tag)
}

object Seats : CompositeIdTable("coverage_seats") {
    val hall = varchar("hall", 10).entityId()
    val number = integer("number").entityId()
    val broken = bool("broken").default(false)
    override val primaryKey = PrimaryKey(hall, number)
}

class Studio(id: EntityID<UUID>) : UUIDEntity(id) {
    companion object : UUIDEntityClass<Studio>(Studios)

    var name by Studios.name
    val films by Film referrersOn Films.studio
}

class Film(id: EntityID<Int>) : IntEntity(id) {
    companion object : IntEntityClass<Film>(Films)

    var title by Films.title
    var studio by Studio referencedOn Films.studio
    var sequelTo by Film optionalReferencedOn Films.sequelTo
    var tags by TagClass via FilmTags
}

class Tag(id: EntityID<UInt>) : UIntEntity(id) {
    var name by Tags.name
}

/** The entity class may also be a separate object that names the entity type. */
object TagClass : UIntEntityClass<Tag>(Tags, Tag::class.java)

class Seat(id: EntityID<CompositeID>) : CompositeEntity(id) {
    companion object : CompositeEntityClass<Seat>(Seats)

    var broken by Seats.broken
}

/** Creates, links, eagerly loads and deletes entities in the current transaction. */
fun entityRoundTrip(): List<String> {
    SchemaUtils.create(Studios, Films, Tags, FilmTags, Seats)
    val studio = Studio.new { name = "studio" }
    val first = Film.new { title = "first"; this.studio = studio }
    val second = Film.new { title = "second"; this.studio = studio; sequelTo = first }
    second.tags = SizedCollection(listOf(TagClass.new { name = "space" }))
    Seat.new(CompositeID { it[Seats.hall] = "A"; it[Seats.number] = 7 }) { broken = true }
    // Leave the cache, so that every entity is built again from a row.
    val cache = TransactionManager.current().entityCache
    cache.flush()
    cache.clear()
    val films = Film.all().orderBy(Films.id to org.jetbrains.exposed.v1.core.SortOrder.ASC)
        .with(Film::studio, Film::sequelTo, Film::tags).toList()
    val found = Studio.all().with(Studio::films).single()
    val result = films.map { "${it.title} ${it.studio.name} ${it.sequelTo?.title} ${it.tags.map(Tag::name)}" } +
        "${found.films.count()} films" + "broken ${Seat.all().single().broken}"
    Film.find { Films.title eq "second" }.single().apply { tags = SizedCollection(emptyList()); delete() }
    check(Film.count() == 1L)
    return result
}
