package io.github.darkryh.katalyst.gradle

import org.gradle.api.Plugin
import org.gradle.api.Project

/** Configures a Kotlin JVM library and links a Katalyst boot plan for each test suite. */
class KatalystLibraryPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        target.applyKatalystJvmPlugins(library = true)
    }
}
