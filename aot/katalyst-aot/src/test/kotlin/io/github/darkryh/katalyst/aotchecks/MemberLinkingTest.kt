package io.github.darkryh.katalyst.aotchecks

import io.github.darkryh.katalyst.aot.ClassFiles
import io.github.darkryh.katalyst.aot.KatalystAotCompiler
import io.github.darkryh.katalyst.aot.NativeReflection
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.io.DataInputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class MemberLinkingTest {
    @TempDir
    lateinit var work: File

    private fun JsonObject.names(key: String) =
        get(key)?.jsonArray.orEmpty().map { it.jsonObject.getValue("name").jsonPrimitive.content }

    @Test
    fun `only members that are private in the JVM keep reflection`() {
        val classes = File(javaClass.protectionDomain.codeSource.location.toURI())
        val runtime = System.getProperty("java.class.path").split(File.pathSeparator)
            .map(::File).filter { it.exists() && it.canonicalFile != classes.canonicalFile }
        KatalystAotCompiler.generate(listOf(classes), runtime, Runtime.version().feature(), work.resolve("out"),
            work.resolve("graph.json"), rootsOverride = listOf("member"), mainClass = "example.Main")
        val plan = work.resolve("out/${PlanFormat.RESOURCE}").inputStream().use { PlanFormat.read(DataInputStream(it)) }
        val json = ClassFiles(listOf(classes), runtime, Runtime.version().feature()).use { files ->
            NativeReflection(files).also { it.plan(plan) }.json()
        }
        val members = Json.parseToJsonElement(json).jsonObject.getValue("reflection").jsonArray.map { it.jsonObject }
            .associate { it.getValue("type").jsonPrimitive.content to it.names("methods") + it.names("fields") }
            .filter { it.value.isNotEmpty() }
        assertEquals(mapOf(
            PlanFormat.CALL_SITES to listOf("<init>"),
            "member.fixtures.HiddenConstructed" to listOf("<init>"),
            "member.fixtures.HiddenValueComponent" to listOf("constructor-impl", "box-impl"),
            "member.fixtures.HiddenCompanionTable" to listOf("Companion"),
            "member.fixtures.HiddenCompanionTable\$Companion" to listOf("INSTANCE"), // Probed and expected to be absent.
            "member.foreign.HiddenConstructorTable" to listOf("<init>", "INSTANCE"),
            "member.fixtures.MemberFixturesKt" to listOf("hiddenRoute"),
            "member.fixtures.HiddenProperty" to listOf("transactions"),
            "member.fixtures.HiddenSetter" to listOf("transactions"),
        ), members)
    }
}
