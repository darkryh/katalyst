package com.example.libraries

import com.google.api.client.http.javanet.NetHttpTransport
import com.google.auth.oauth2.ServiceAccountCredentials
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingException
import com.google.firebase.messaging.Message
import com.google.firebase.messaging.Notification
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.security.KeyPairGenerator

private const val REJECTED = """{"error":{"code":400,"message":"Bad target","status":"INVALID_ARGUMENT","details":[
    {"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"INVALID_ARGUMENT"}]}}"""

/** The real client against a local server, with a key made for this run. Nothing leaves the machine. */
fun firebase() {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    var sent = 0
    server.createContext("/") { exchange ->
        val body = exchange.requestBody.readBytes().decodeToString()
        val (status, reply) = if (exchange.requestURI.path == "/token") {
            200 to """{"access_token":"local","expires_in":3600,"token_type":"Bearer"}"""
        } else {
            println(JsonParser.parseString(body))
            if (sent++ == 0) 200 to """{"name":"projects/offline/messages/42"}""" else 400 to REJECTED
        }
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, reply.toByteArray().size.toLong())
        exchange.responseBody.use { it.write(reply.toByteArray()) }
    }
    server.start()
    val base = "http://127.0.0.1:${server.address.port}"
    val transport = NetHttpTransport.Builder().setConnectionFactory { url ->
        URI.create(base + url.path).toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
    }.build()
    val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private
    val credentials = ServiceAccountCredentials.newBuilder().setProjectId("offline")
        .setClientEmail("offline@example.invalid").setClientId("1").setPrivateKey(key).setPrivateKeyId("test")
        .setTokenServerUri(URI.create("$base/token")).setHttpTransportFactory { transport }.build()
    val app = FirebaseApp.initializeApp(
        FirebaseOptions.builder().setCredentials(credentials).setHttpTransport(transport).setProjectId("offline").build(),
    )
    try {
        val message = Message.builder().setToken("device").putData("route", "A")
            .setNotification(Notification.builder().setTitle("Info").build()).build()
        val client = FirebaseMessaging.getInstance(app)
        println(client.send(message, true))
        println(runCatching { client.send(message, true) }.exceptionOrNull().let { (it as FirebaseMessagingException).messagingErrorCode })
    } finally {
        app.delete()
        server.stop(0)
    }
}
