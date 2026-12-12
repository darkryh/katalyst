plugins {
    id("io.github.darkryh.katalyst") version "1.0.0-beta10"
    id("org.graalvm.buildtools.native") version "1.1.21"
}

group = "com.example"
application { mainClass = "com.example.smoke.SmokeAppKt" }

dependencies {
    implementation(platform("io.github.darkryh.katalyst:katalyst-bom:1.0.0-beta10"))
    for (starter in listOf("web", "engine-cio", "persistence", "migrations", "scheduler")) {
        implementation("io.github.darkryh.katalyst:katalyst-starter-$starter")
    }
}

graalvmNative {
    binaries.named("main") {
        buildArgs.add("--exact-reachability-metadata")
    }
}
