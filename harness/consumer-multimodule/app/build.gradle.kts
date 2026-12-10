plugins {
    id("multimodule.katalyst-jvm")
    application
    id("com.gradleup.shadow") version "9.2.1"
}

dependencies {
    implementation(project(":feature"))
    implementation(platform(libs.katalyst.bom))
    implementation("io.github.darkryh.katalyst:katalyst-starter-web")
    implementation("io.github.darkryh.katalyst:katalyst-starter-engine-netty")
}

application {
    mainClass = "multimodule.app.MainKt"
}

tasks.shadowJar {
    archiveFileName = "app-all.jar"
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    mergeServiceFiles()
    filesNotMatching("META-INF/services/**") {
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    manifest.attributes["Multi-Release"] = "true"
}
