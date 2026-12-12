plugins {
    id("io.github.darkryh.katalyst.library")
}

dependencies {
    api(platform("io.github.darkryh.katalyst:katalyst-bom:1.0.0-beta10"))
    api("io.github.darkryh.katalyst:katalyst-starter-persistence")
    api("org.jetbrains.exposed:exposed-java-time:1.6.1")
    api("org.jetbrains.exposed:exposed-json:1.6.1")
    implementation("org.postgresql:postgresql:42.7.15")
}
