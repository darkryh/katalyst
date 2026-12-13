package com.example.libraries

import ai.koog.serialization.kotlinx.KotlinxSerializer
import ai.koog.serialization.kotlinx.toKoogJSONObject
import com.example.tools.OrderTools
import com.example.tools.ParcelTools
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

private val calls = mapOf(
    "opens" to listOf("{}"),
    "price" to listOf(
        """{"parcels":[{"label":"A","weight":3},{"label":"B","weight":1,"lid":{}}],"mode":"ROAD"}""",
        """{"parcels":[],"mode":"AIR","times":3}""",
    ),
    "total" to listOf("""{"costs":{"a":{"cents":17},"b":{"cents":3}},"tag":null}"""),
    "choose" to listOf("""{"choice":{"type":"pick","key":"blue"}}""", """{"choice":{"type":"skip","why":"late"}}"""),
    "track" to listOf("""{"id":47}"""),
    "open" to listOf("""{"token":"abc"}"""),
)

fun koog() = runBlocking {
    val tools = listOf(ParcelTools(), OrderTools()).flatMap { it.asTools() }.sortedBy { it.name }
    check(tools.map { it.name }.toSet() == calls.keys) { tools.map { it.name } }
    for (tool in tools) {
        println(tool.descriptor)
        for (input in calls.getValue(tool.name)) {
            val args = tool.decodeArgs(Json.parseToJsonElement(input).jsonObject.toKoogJSONObject(), KotlinxSerializer())
            println("${tool.name} -> ${tool.execute(args)}")
        }
    }
}
