plugins {
    id("io.github.darkryh.katalyst.conventions.ktor-server")
    // Needed by the request-body tests ([@Serializable] DTOs); main declares none, so the public API is unchanged.
    id("org.jetbrains.kotlin.plugin.serialization")
}

dependencies {
    // Katalyst modules
    implementation(projects.katalystCore)
    implementation(libs.kotlinx.serialization.json)

    // Ktor WebSocket stack
    api(libs.ktor.server.web.sockets)

    // Testing
    testImplementation(libs.ktor.client.websockets)
}
