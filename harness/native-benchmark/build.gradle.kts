plugins {
    id("io.github.darkryh.katalyst") version "1.0.0-beta10"
    id("org.graalvm.buildtools.native") version "1.1.21"
}

group = "com.example"
val engine = providers.gradleProperty("engine").get()
require(engine in listOf("netty", "cio"))
kotlin.sourceSets.main { kotlin.srcDir("src/$engine/kotlin") }
application { mainClass = "com.example.bench.MainKt" }

dependencies {
    implementation(platform("io.github.darkryh.katalyst:katalyst-bom:1.0.0-beta10"))
    for (starter in listOf("web", "engine-$engine", "persistence", "migrations", "scheduler")) {
        implementation("io.github.darkryh.katalyst:katalyst-starter-$starter")
    }
}

// The only database in this workload is PostgreSQL.
configurations.runtimeClasspath { exclude(group = "com.h2database", module = "h2") }
