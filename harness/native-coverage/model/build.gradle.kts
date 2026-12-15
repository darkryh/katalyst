plugins {
    id("io.github.darkryh.katalyst.library")
}

dependencies {
    api("io.github.darkryh.katalyst:katalyst-starter-persistence")
    api("org.jetbrains.exposed:exposed-java-time")
    api("org.jetbrains.exposed:exposed-json:1.6.2")
    implementation("org.postgresql:postgresql")
}
