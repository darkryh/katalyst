plugins {
    id("io.github.darkryh.katalyst.conventions.common")
}

dependencies {
    testImplementation(project(":database-test-support"))
    // Internal modules
    implementation(projects.katalystEvents)

    // Persistence stack (Exposed)
    api(libs.exposed.core)
    api(libs.exposed.jdbc)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.slf4j.api)

    // Testing
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.platform.launcher)
    testImplementation(libs.h2)
    testImplementation(libs.hikari)
    testImplementation(libs.logback)
    testImplementation(libs.exposed.dao)
}

tasks.test {
    doNotTrackState("Integration tests depend on live database state")
}

// Per-module coverage floor (ratchet — raise as coverage grows; never lower). See TESTING_STRATEGY.md.
kover {
    reports {
        verify {
            rule {
                minBound(40) // baseline ~43% line coverage; grow toward 60%+ (Phase 1 remainder)
            }
        }
    }
}
