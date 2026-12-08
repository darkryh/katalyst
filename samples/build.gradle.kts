plugins {
    kotlin("jvm") version "2.5.0" apply false
    id("io.ktor.plugin") version "3.6.2" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.5.0" apply false
    id("org.jetbrains.kotlinx.kover") version "0.9.11"
}

subprojects {
    apply(plugin = "org.jetbrains.kotlinx.kover")
}
