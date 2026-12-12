plugins {
    id("io.github.darkryh.katalyst.conventions.common")
}

dependencies {
    api(projects.katalystAotSpi)
    implementation(projects.katalystDiscoveryModel)
    implementation(libs.asm)
    implementation("org.ow2.asm:asm-tree:${libs.versions.asm.get()}")
    implementation("org.ow2.asm:asm-analysis:${libs.versions.asm.get()}")
    implementation(kotlin("metadata-jvm"))
    implementation(libs.kotlinx.serialization.json)

    testImplementation(projects.katalystDi)
    testImplementation(projects.katalystCore)
    testImplementation(projects.katalystKtor)
    testImplementation(projects.katalystPersistence)
    testImplementation(projects.katalystTransactions)
    testImplementation(projects.katalystConfigProvider)
    testImplementation(libs.exposed.core)
    testImplementation(libs.ktor.server.core)
    testImplementation(libs.logback)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.platform.launcher)
}

kotlin.sourceSets.test {
    kotlin.srcDir(rootProject.file("harness/discovery-snapshots/src/test/kotlin"))
    kotlin.srcDir(rootProject.file("harness/member-invocation/src/test/kotlin"))
}
