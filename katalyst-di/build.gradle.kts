plugins {
    id("io.github.darkryh.katalyst.conventions.common")
    id("io.github.darkryh.katalyst.conventions.test-plans")
}

dependencies {
    testImplementation(project(":database-test-support"))
    // Katalyst modules orchestrated by DI
    implementation(projects.katalystConventions)
    implementation(projects.katalystDiscoveryModel)
    implementation(projects.katalystCore)
    implementation(projects.katalystTransactions)
    implementation(projects.katalystPersistence)
    implementation(projects.katalystKtor)
    implementation(projects.katalystConfigProvider)
    implementation(projects.katalystConfigSpi)

    // Event system modules
    implementation(projects.katalystEvents)
    implementation(projects.katalystEventsBus)

    // Persistence discovery support
    implementation(libs.exposed.core)
    implementation(libs.exposed.dao)
    implementation(libs.exposed.jdbc)

    // Ktor integration
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.host.common)

    // Language/runtime utilities
    implementation(kotlin("reflect"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.slf4j.api)

    // Testing
    testImplementation(libs.exposed.core)
    testImplementation(libs.exposed.dao)
    testImplementation(libs.exposed.jdbc)
    testImplementation(libs.h2)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.server.content.negotiation)
    testImplementation(libs.ktor.serialization.kotlinx.json)
    testImplementation(libs.junit.platform.launcher)
    testImplementation(testFixtures(projects.katalystTestingCore))
    // Compile-scope, not runtime-only: the shutdown close-order contract
    // (BeanEngineCloseContractTest) must run against the real KoinBeanEngine as well as the
    // in-module TestBeanEngine, so it needs the type at compile time.
    testImplementation(projects.katalystKoinBean)
    testImplementation(projects.katalystKtorEngineNetty)
    testImplementation(projects.katalystKtorEngineJetty)
    testImplementation(projects.katalystKtorEngineCio)
    testImplementation(projects.katalystAot)
    testImplementation(projects.katalystConfigYaml)
    testImplementation(libs.logback)
}

tasks.test {
    doNotTrackState("Integration tests depend on live database state")
}

// Per-module coverage floor (ratchet — raise as coverage grows; never lower). See TESTING_STRATEGY.md.
kover {
    reports {
        verify {
            rule {
                minBound(50) // baseline ~55% line coverage
            }
        }
    }
}

kotlin.sourceSets.test {
    kotlin.srcDir(rootProject.file("harness/discovery-snapshots/src/test/kotlin"))
    kotlin.srcDir(rootProject.file("harness/member-invocation/src/test/kotlin"))
}

// Deliberately unlinkable fixtures are exercised through the linker's diagnostics, not linked into the suite's plan.
katalystTestPlans {
    excludeRoots("exactmember.unsupported")
}
