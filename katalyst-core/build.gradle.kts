plugins {
    id("io.github.darkryh.katalyst.conventions.common")
}

dependencies {
    // Kotlin runtime & DI infrastructure
    implementation(projects.katalystTransactions)

    // Startup phase timing logs through slf4j (see core.startup.StartupPhaseTimer)
    implementation(libs.slf4j.api)

    // Persistence (Exposed)
    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)

    testImplementation(libs.kotlinx.coroutines.test)
}
