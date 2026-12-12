package com.example.coverage

import com.example.model.Animal
import com.example.model.Circle
import com.example.model.Contextuals
import com.example.model.Crew
import com.example.model.Item
import com.example.model.Mood
import com.example.model.Named
import com.example.model.Page
import com.example.model.Shape
import com.example.model.Singleton
import com.example.model.Two
import com.example.model.wireJson
import io.github.darkryh.katalyst.ktor.builder.katalystRouting
import io.github.darkryh.katalyst.ktor.websocket.katalystWebSockets
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.util.reflect.typeInfo
import io.ktor.websocket.WebSocketSession

/** Reads the body as [T] and answers with the decoded value, so both directions look up the serializer by type. */
private inline fun <reified T : Any> Route.echo(path: String) = post("/json/$path") {
    call.respond<T>(call.receive<T>())
}

@Suppress("unused")
fun Route.jsonRoutes() = katalystRouting {
    echo<Item>("class")
    echo<Page<Item>>("generic")
    echo<Page<Two<Mood, Page<Int?>>>>("nested-generic")
    echo<List<Item>>("list")
    echo<Map<String, List<Item>>>("map")
    echo<Set<Mood>>("set")
    echo<Array<Item>>("array")
    echo<Pair<Item, Int>>("pair")
    echo<Shape>("sealed")
    echo<List<Shape>>("sealed-list")
    echo<Circle>("sealed-leaf")
    echo<Animal>("open")
    echo<Crew>("interface")
    echo<Named>("named-companion")
    echo<Singleton>("object")
    echo<Mood>("enum")
    echo<Contextuals>("contextual")
}

private val frames = KotlinxWebsocketSerializationConverter(wireJson)

private suspend inline fun <reified T : Any> WebSocketSession.echoFrame() {
    val value = frames.deserialize(Charsets.UTF_8, typeInfo<T>(), incoming.receive())
    send(frames.serialize(Charsets.UTF_8, typeInfo<T>(), value))
}

@Suppress("unused")
fun Route.jsonSocket() = katalystWebSockets {
    webSocket("/ws/json") {
        echoFrame<Shape>()
        echoFrame<Page<Item>>()
        echoFrame<Crew>()
        echoFrame<Contextuals>()
        echoFrame<Named>()
    }
}
