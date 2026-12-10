plugins {
    `java-library`
    id("multimodule.katalyst-jvm")
}

dependencies {
    api(platform(libs.katalyst.bom))
    api("io.github.darkryh.katalyst:katalyst-starter-persistence")
}
