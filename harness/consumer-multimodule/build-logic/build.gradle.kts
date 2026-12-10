plugins {
    `kotlin-dsl`
}

repositories {
    exclusiveContent {
        forRepository { mavenLocal() }
        filter { includeGroup("io.github.darkryh.katalyst") }
    }
    mavenCentral()
    gradlePluginPortal()
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    implementation(libs.katalyst.aot.plugin)
}
