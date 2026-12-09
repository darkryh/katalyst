plugins {
    id("io.github.darkryh.katalyst.conventions.common")
}

dependencies {
    // Katalyst core - provides ConfigProvider, ConfigValidator interfaces
    implementation(projects.katalystCore)

    // The manual ConfigBinder.bind/bindBinding API binds through Kotlin reflection
    implementation(kotlin("reflect"))
    implementation(libs.slf4j.api)

    // An SLF4J binding on the test classpath: the near-miss tests assert that a set-but-unmatched
    // configuration key is reported, which needs a real appender to capture.
    testImplementation(libs.logback)
}

kotlin.sourceSets.test {
    kotlin.srcDir(rootProject.file("harness/discovery-snapshots/src/test/kotlin"))
}
