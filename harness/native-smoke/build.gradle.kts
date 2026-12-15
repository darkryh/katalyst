plugins {
    id("io.github.darkryh.katalyst") version "1.0.0-RC1"
}

group = "com.example"
application { mainClass = "com.example.smoke.SmokeAppKt" }

dependencies {
    for (starter in listOf("web", "engine-cio", "persistence", "migrations", "scheduler")) {
        implementation("io.github.darkryh.katalyst:katalyst-starter-$starter")
    }
}

katalyst {
    native {
        enabled.set(true)
        buildArgs.add("--exact-reachability-metadata")
    }
}

if (providers.gradleProperty("smokePgo").isPresent) {
    fun io.github.darkryh.katalyst.gradle.NativeWorkload.smoke() {
        readinessUrl.set("http://127.0.0.1:18099/ping")
        environment.putAll(mapOf(
            "SERVER_HOST" to "127.0.0.1",
            "SERVER_PORT" to "18099",
            "DB_URL" to "jdbc:h2:mem:smoke;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
            "DB_DRIVER" to "org.h2.Driver",
            "DB_USERNAME" to "sa",
            "DB_PASSWORD" to "",
        ))
        command.set(listOf("python3", "pgo-smoke.py"))
        latency {
            path.set("/ping")
            requestsPerSecond.set(100)
            warmupSeconds.set(1)
            durationSeconds.set(5)
        }
    }
    katalyst {
        native {
            pgo {
                buildArgs.addAll("-J-Xmx6500m", "-J-XX:MaxNewSize=600m", "-J-XX:+UseCompactObjectHeaders", "--parallelism=3")
                training { smoke() }
                verification {
                    smoke()
                    latency { maxP99Millis.set(500) }
                }
            }
        }
    }
}
