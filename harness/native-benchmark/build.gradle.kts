plugins {
    id("io.github.darkryh.katalyst") version "1.0.0-RC1"
}

katalyst { native { enabled.set(true) } }

group = "com.example"
val engine = providers.gradleProperty("engine").get()
require(engine in listOf("netty", "cio"))
kotlin.sourceSets.main { kotlin.srcDir("src/$engine/kotlin") }
application { mainClass = "com.example.bench.MainKt" }

dependencies {
    for (starter in listOf("web", "engine-$engine", "persistence", "migrations", "scheduler")) {
        implementation("io.github.darkryh.katalyst:katalyst-starter-$starter")
    }
}

// The only database in this workload is PostgreSQL.
configurations.runtimeClasspath { exclude(group = "com.h2database", module = "h2") }
