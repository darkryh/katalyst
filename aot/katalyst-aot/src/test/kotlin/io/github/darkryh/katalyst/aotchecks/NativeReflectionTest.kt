package io.github.darkryh.katalyst.aotchecks

import io.github.darkryh.katalyst.aot.ClassFiles
import io.github.darkryh.katalyst.aot.NativeReflection
import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.PlanComponent
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanDependency
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class NativeReflectionTest {
    @Test
    fun `only indirect construction registers the descriptor and Kotlin default bridge`() {
        val parameter = PlanDependency("java.lang.String", "label", null, true, false, true)
        val direct = PlanComponent("fixture.Direct", emptyList(), emptyList(), emptyList(), true, true,
            listOf(parameter), "(Ljava/lang/String;)V", 0, null, false)
        val private = direct.copy(name = "fixture.Private", factory = PlanFormat.NO_CALL_SITE, fallback = "JVM access")
        val plan = PlanData(listOf("fixture"), 25, ClasspathSeal("", emptyList()), emptyMap(),
            listOf(direct, private), emptyList(), emptyList(), emptyList(), emptyList())
        ClassFiles(emptyList(), emptyList(), 25).use { files ->
            val metadata = NativeReflection(files)
            metadata.plan(plan, emptySet())
            val entries = Json.parseToJsonElement(metadata.json()).jsonObject.getValue("reflection").jsonArray
                .associate { it.jsonObject.getValue("type").jsonPrimitive.content to it.jsonObject }
            assertFalse("methods" in entries.getValue("fixture.Direct"))
            val calls = entries.getValue("fixture.Private").getValue("methods").jsonArray
            assertEquals(listOf(
                listOf("java.lang.String"),
                listOf("java.lang.String", "int", "kotlin.jvm.internal.DefaultConstructorMarker"),
            ), calls.map { call ->
                assertEquals("<init>", call.jsonObject.getValue("name").jsonPrimitive.content)
                call.jsonObject.getValue("parameterTypes").jsonArray.map { it.jsonPrimitive.content }
            })
        }
    }
}
