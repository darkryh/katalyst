package io.github.darkryh.katalyst.tui.embedded

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/** Checks every hand-written native-image metadata file. This module's tests see all the modules that ship one. */
class NativeMetadataTest {
    private val loader = javaClass.classLoader

    // H2 probes this optional library, and the entry makes the probe report that it is absent.
    private val absent = setOf("org.locationtech.jts.geom.Geometry")

    @Test
    fun `every registered type and member exists`() {
        val modules = listOf("di", "config-yaml", "persistence", "telemetry", "starter-core", "ktor-engine-netty", "ktor-engine-jetty").map { "katalyst-$it" }
        val problems = modules.flatMap { module ->
            val resource = "META-INF/native-image/io.github.darkryh.katalyst/$module/reachability-metadata.json"
            val metadata = Json.parseToJsonElement(checkNotNull(loader.getResource(resource)) { resource }.readText()).jsonObject
            val entries = metadata["resources"]?.jsonArray.orEmpty() + metadata["reflection"]?.jsonArray.orEmpty()
            entries.map { it.jsonObject }.flatMap(::missing).map { "$module: $it" }
        }
        assertEquals(emptyList(), problems)
    }

    private fun missing(entry: JsonObject): List<String> {
        val condition = entry["condition"]?.jsonObject?.text("typeReached")
        val name = entry["type"]?.jsonPrimitive?.content
        val missing = listOfNotNull(condition, name).filter { it !in absent && load(it) == null }
        val type = name?.let(::load) ?: return missing
        return missing + entry["fields"]?.jsonArray.orEmpty().map { it.text("name") }
            .filter { field -> type.declaredFields.none { it.name == field } }.map { "$name.$it" } +
            entry["methods"]?.jsonArray.orEmpty().map { method ->
                method.text("name") to method.jsonObject.getValue("parameterTypes").jsonArray.map { it.jsonPrimitive.content }
            }.filter { (method, parameters) ->
                val declared = if (method == "<init>") type.declaredConstructors.toList() else type.declaredMethods.filter { it.name == method }
                declared.none { candidate -> candidate.parameterTypes.map { it.typeName } == parameters }
            }.map { (method, parameters) -> "$name.$method$parameters" }
    }

    private fun JsonElement.text(key: String) = jsonObject.getValue(key).jsonPrimitive.content

    private fun load(name: String): Class<*>? =
        if (name.endsWith("[]")) load(name.removeSuffix("[]"))?.arrayType()
        else Class.forPrimitiveName(name) ?: runCatching { Class.forName(name, false, loader) }.getOrNull()
}
