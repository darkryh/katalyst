plugins {
    `java-library`
    id("multimodule.katalyst-jvm")
}

dependencies {
    implementation(project(":core"))
    testImplementation("io.github.darkryh.katalyst:katalyst-starter-test")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}

val seed by tasks.registering(JavaExec::class) {
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "multimodule.feature.SeedKt"
}

val seedWithResources by tasks.registering(JavaExec::class) {
    classpath = sourceSets.test.get().runtimeClasspath + files("seed-config")
    mainClass = "multimodule.feature.SeedKt"
    args("seed-marker.txt")
}

katalyst {
    link(seed)
    link(seedWithResources)
}
