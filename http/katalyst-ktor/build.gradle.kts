plugins {
    id("io.github.darkryh.katalyst.conventions.ktor-server")
    // Needed by the request-body tests ([@Serializable] DTOs); main declares none, so the public API is unchanged.
    id("org.jetbrains.kotlin.plugin.serialization")
}

dependencies {
    // Katalyst modules
    implementation(projects.katalystCore)
    implementation(projects.katalystScanner)

    // Ktor WebSocket stack
    api(libs.ktor.server.web.sockets)

    // Kotlin
    implementation(kotlin("reflect"))

    // Testing
    testImplementation(libs.ktor.client.websockets)
}
