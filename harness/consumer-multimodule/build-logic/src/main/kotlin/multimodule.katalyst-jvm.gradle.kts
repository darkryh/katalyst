import org.jetbrains.kotlin.gradle.plugin.KotlinPluginWrapper

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("io.github.darkryh.katalyst.aot")
}

kotlin {
    jvmToolchain(25)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
    }
}

val appliedKgpVersion = plugins.getPlugin(KotlinPluginWrapper::class.java).pluginVersion
val verifyKgpVersion by tasks.registering {
    val projectPath = project.path
    doLast {
        check(appliedKgpVersion == "2.4.21") {
            "Expected applied Kotlin Gradle plugin 2.4.21, got $appliedKgpVersion"
        }
        println("KGP_VERSION $projectPath $appliedKgpVersion")
    }
}
tasks.named("check") {
    dependsOn(verifyKgpVersion)
}
