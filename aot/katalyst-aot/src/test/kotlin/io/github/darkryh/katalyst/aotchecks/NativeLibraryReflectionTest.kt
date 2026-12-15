package io.github.darkryh.katalyst.aotchecks

import io.github.darkryh.katalyst.aot.ClassFiles
import io.github.darkryh.katalyst.aot.NativeIndex
import io.github.darkryh.katalyst.aot.NativeReflection
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.handler.ssl.SslHandler
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.dao.IntEntity
import org.jetbrains.exposed.v1.dao.IntEntityClass
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Serializable class Pair2<A, B>(val first: A, val second: B)
@Serializable class Named(val value: Int) { companion object Factory }

abstract class ScaledColumnType<T>(open val scale: Int) : ColumnType<T>() {
    override fun sqlType() = "BIGINT"
    val unused = 0
}
abstract class PlainColumnType : ColumnType<Long>()
class CentsColumnType(scale: Int, val currency: String = "EUR") : ScaledColumnType<Long>(scale) {
    var strict = false
    override fun valueFromDB(value: Any) = value as Long
}

object Owners : IntIdTable() { val name = varchar("name", 10) }
object Pets : IntIdTable() { val owner = reference("owner", Owners) }
class Owner(id: EntityID<Int>) : IntEntity(id) { var name by Owners.name }
object OwnerClass : IntEntityClass<Owner>(Owners, Owner::class.java)
class Pet(id: EntityID<Int>) : IntEntity(id) {
    companion object : IntEntityClass<Pet>(Pets)
    var owner by OwnerClass referencedOn Pets.owner
}

class AuditHandler : ChannelInboundHandlerAdapter()

/** What kotlinx.serialization, Exposed and Netty reflect on, found by reading the whole classpath. */
class NativeLibraryReflectionTest {
    private val entries: Map<String, JsonObject> by lazy {
        val classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File).filter(File::exists)
        val version = Runtime.version().feature()
        ClassFiles(emptyList(), classpath, version).use { files ->
            val metadata = NativeReflection(files)
            val cache = Files.createTempDirectory("native-index").toFile()
            val index = NativeIndex()
            try {
                classpath.forEachIndexed { position, entry -> index.add(files, entry, cache, version, byteArrayOf(position.toByte())) }
            } finally {
                cache.deleteRecursively()
            }
            metadata.libraries(index.libraries)
            Json.parseToJsonElement(metadata.json()).jsonObject.getValue("reflection").jsonArray.map { it.jsonObject }
                .associateBy { it.getValue("type").jsonPrimitive.content }
        }
    }

    private fun entry(type: Class<*>) = checkNotNull(entries[type.name]) { "${type.name} is not registered" }
    private fun fields(type: Class<*>) =
        entry(type)["fields"]?.jsonArray.orEmpty().map { it.jsonObject.getValue("name").jsonPrimitive.content }.toSet()
    private fun methods(type: Class<*>) = entry(type)["methods"]?.jsonArray.orEmpty().map { method ->
        val types = method.jsonObject.getValue("parameterTypes").jsonArray.map { it.jsonPrimitive.content.substringAfterLast('.') }
        "${method.jsonObject.getValue("name").jsonPrimitive.content}(${types.joinToString()})"
    }.toSet()
    private fun condition(type: Class<*>) =
        entry(type).getValue("condition").jsonObject.getValue("typeReached").jsonPrimitive.content

    @Test
    fun `a generic serializer takes the serializers of its type arguments`() {
        assertEquals(setOf("Companion"), fields(Pair2::class.java))
        assertEquals(setOf("serializer(KSerializer, KSerializer)"), methods(Pair2.Companion::class.java))
    }

    @Test
    fun `a named companion is registered under its own name`() {
        assertEquals(setOf("Companion", "Factory"), fields(Named::class.java))
        assertEquals(setOf("serializer()"), methods(Named.Factory::class.java))
    }

    @Test
    fun `a column type registers the members that Exposed uses to copy it`() {
        assertEquals(setOf("<init>(int, String)", "getCurrency()", "getStrict()", "setStrict(boolean)"), methods(CentsColumnType::class.java))
        assertEquals(CentsColumnType::class.java.name, condition(CentsColumnType::class.java))
        // The parameter `scale` is not a property of the class itself. Exposed reads the inherited one.
        assertEquals(setOf("<init>(int)", "getScale()"), methods(ScaledColumnType::class.java) + "<init>(int)")
        assertEquals(setOf("getNullable()", "setNullable(boolean)"), methods(ColumnType::class.java))
        // Nothing to read here, but Kotlin still looks for the inherited members in each class of the hierarchy.
        assertEquals(emptySet(), methods(PlainColumnType::class.java))
        assertTrue("<init>()" in methods(org.jetbrains.exposed.v1.core.LongColumnType::class.java))
        assertEquals(setOf("<init>(int, String)", "getColLength()"), methods(org.jetbrains.exposed.v1.core.VarCharColumnType::class.java))
        assertEquals(setOf("getCollate()"), methods(org.jetbrains.exposed.v1.core.StringColumnType::class.java))
    }

    @Test
    fun `an entity registers its constructor and the delegates that eager loading reads`() {
        assertEquals(setOf("<init>(EntityID)"), methods(Owner::class.java))
        assertEquals("org.jetbrains.exposed.v1.dao.EntityClass", condition(Owner::class.java))
        assertEquals("org.jetbrains.exposed.v1.dao.EntityClass", condition(org.jetbrains.exposed.v1.dao.Entity::class.java))
        assertEquals(setOf("owner\$delegate"), fields(Pet::class.java))
        assertEquals(setOf("<init>(EntityID)"), methods(Pet::class.java))
    }

    @Test
    fun `every Netty channel handler can be asked which events it skips`() {
        for (handler in listOf(AuditHandler::class.java, SslHandler::class.java, Class.forName("io.ktor.server.netty.http1.NettyHttp1Handler"))) {
            assertEquals(handler.name, condition(handler))
        }
    }
}
