plugins {
    `java-library`
    id("multimodule.katalyst-jvm")
}

dependencies {
    testImplementation(project(":app"))
    testImplementation(platform(libs.katalyst.bom))
    testImplementation("io.github.darkryh.katalyst:katalyst-starter-test")
}
