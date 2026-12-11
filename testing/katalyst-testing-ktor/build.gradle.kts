plugins {
    id("io.github.darkryh.katalyst.conventions.testing")
    id("io.github.darkryh.katalyst.conventions.test-plans")
}

dependencies {
    api(project(":katalyst-testing-core"))
    implementation(project(":katalyst-ktor"))
    api(libs.ktor.server.test.host)
    testImplementation(libs.ktor.server.auth)
    testImplementation(libs.kotlinx.serialization.json)
}
