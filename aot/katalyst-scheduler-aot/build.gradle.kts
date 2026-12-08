plugins {
    id("io.github.darkryh.katalyst.conventions.common")
}

// Build-time companion of katalyst-scheduler: resolved by the Katalyst Gradle plugin from the descriptor inside the
// scheduler's runtime jar, loaded in an isolated class loader. Never on an application's runtime classpath.
dependencies {
    implementation(projects.katalystAotSpi)
    implementation(projects.katalystDiscoveryModel)

    testImplementation(projects.katalystAot)
    testImplementation(projects.katalystScheduler)
    testImplementation(projects.katalystDi)
    testImplementation(projects.katalystCore)
    testImplementation(kotlin("reflect"))
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.platform.launcher)
}
