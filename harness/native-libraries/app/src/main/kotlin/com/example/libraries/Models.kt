package com.example.libraries

import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.google.gson.Gson
import org.thymeleaf.TemplateEngine
import org.thymeleaf.context.Context
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver
import org.yaml.snakeyaml.Yaml
import java.util.Locale

enum class Tier(val label: String) { EXPRESS("fast"), BASIC("slow") }

// Reached only through the rule for Change.
open class Audited(var author: String = "nobody")
data class Stop(val name: String = "unknown", val count: Int = 8, val span: Pair<Int, Int> = 1 to 2) : Audited()

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
sealed class Change {
    @JsonTypeName("add") data class Add(val stops: List<Stop>, val index: Map<String, Stop>, val tier: Tier) : Change()
    @JsonTypeName("drop") data class Drop(val id: Int) : Change()
}

fun jackson() {
    val mapper = jacksonObjectMapper()
    val add = mapper.readValue<Change>(
        """{"kind":"add","stops":[{"name":"Lima","author":"Ana"}],"index":{"A":{"count":4,"span":{"first":3,"second":4}}},"tier":"EXPRESS"}""",
    ) as Change.Add
    check(add.stops.single().run { name == "Lima" && count == 8 && author == "Ana" }) { add }
    check(add.index.getValue("A") == Stop(count = 4, span = 3 to 4)) { add }
    val drop = mapper.readValue<Change>("""{"kind":"drop","id":7}""")
    for (change in listOf(add, drop)) {
        val text = mapper.writeValueAsString(change)
        check(mapper.readValue<Change>(text) == change)
        println(mapper.readValue<JsonNode>(text))
    }
}

// Gson writes fields directly.
data class Leg(val from: String, val minutes: Int)
class Board(val legs: Array<Leg>, val grid: Array<Array<Tier>>)
data class Route(val legs: List<Leg>, val byDay: Map<String, Leg>, val tier: Tier)

fun gson() {
    val gson = Gson()
    val leg = """{"from":"Quito","minutes":30}"""
    val route = gson.fromJson("""{"legs":[$leg],"byDay":{"mon":$leg},"tier":"BASIC"}""", Route::class.java)
    check(route == Route(listOf(Leg("Quito", 30)), mapOf("mon" to Leg("Quito", 30)), Tier.BASIC)) { route }
    println(gson.toJson(route))
    println(gson.toJson(gson.fromJson("""{"legs":[$leg],"grid":[["BASIC"],[]]}""", Board::class.java)))
}

/** No rule selects this class, so the native run must fail. Otherwise the other results would prove nothing. */
class Unregistered { var value = 0 }

fun unregistered() = println(Gson().fromJson("""{"value":3}""", Unregistered::class.java).value)

open class Limits { var rate = 0 }
class Settings : Limits() {
    var region = ""
    var tags: List<String> = emptyList()
}

fun yaml() {
    val settings = Yaml().loadAs("region: East\nrate: 11\ntags: [a, b]", Settings::class.java)
    println("${settings.region} ${settings.rate} ${settings.tags}")
}

data class Row(val name: String, val show: Boolean, val tier: Tier)
data class Page(val title: String, val rows: List<Row>)

fun thymeleaf() {
    val engine = TemplateEngine().apply {
        setTemplateResolver(ClassLoaderTemplateResolver().apply { prefix = "views/"; suffix = ".html" })
    }
    val rows = listOf(Row("A&B", true, Tier.EXPRESS), Row("hidden", false, Tier.BASIC))
    val html = engine.process("order", Context(Locale.ENGLISH, mapOf("order" to Page("Quito", rows))))
    check("A&amp;B fast" in html && "hidden" !in html) { html }
    println(html.trim())
}
