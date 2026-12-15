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

    // The JDK's fontconfig classes exist only on Linux, where CI checks them.
    private val linux = System.getProperty("os.name") == "Linux"

    // H2 probes this optional library, and the entry makes the probe report that it is absent.
    private val absent = setOf("org.locationtech.jts.geom.Geometry")

    @Test
    fun `every registered type and member exists`() {
        val modules = listOf("di", "config-yaml", "persistence", "telemetry", "ktor-engine-netty", "ktor-engine-jetty").map { "katalyst-$it" }
        val entries = modules.flatMap { module ->
            read("$module/reachability-metadata.json").jsonObject.values.flatMap { it.jsonArray }.map { module to it.jsonObject }
        } + desktop().map { "java-desktop" to it }
        val problems = entries.flatMap { (module, entry) -> missing(entry).map { module to it } }
            .filterNot { (module, name) -> module == "java-desktop" && !linux && name.startsWith("sun.font.FontConfigManager") }
        assertEquals(emptyList(), problems)
    }

    /** GraalVM 25 adds a type in `reachability-metadata.json` to every image, whatever its condition says. */
    @Test
    fun `the metadata of the JDK costs nothing in an image that does not use it`() {
        val resources = read("java-desktop/reachability-metadata.json").jsonObject
        assertEquals(setOf("resources"), resources.keys)
        assertEquals(emptyList(), desktop().filter { it["condition"] == null })
    }

    /** JNI and reflective lookups of the JDK's own graphics code, and its resources. */
    private fun desktop() = read("java-desktop/reachability-metadata.json").jsonObject.getValue("resources").jsonArray
        .plus(read("java-desktop/jni-config.json").jsonArray).plus(read("java-desktop/reflect-config.json").jsonArray)
        .map { it.jsonObject }

    private fun read(file: String): JsonElement {
        val resource = "META-INF/native-image/io.github.darkryh.katalyst/$file"
        return Json.parseToJsonElement(checkNotNull(loader.getResource(resource)) { resource }.readText())
    }

    private fun missing(entry: JsonObject): List<String> {
        val condition = entry["condition"]?.jsonObject?.values?.single()?.jsonPrimitive?.content
        val name = (entry["type"] ?: entry["name"])?.jsonPrimitive?.content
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
