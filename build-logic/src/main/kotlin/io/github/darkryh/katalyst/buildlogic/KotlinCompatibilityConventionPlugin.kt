package io.github.darkryh.katalyst.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.named
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

/** Sets the Kotlin compatibility level for published JVM code. */
class KotlinCompatibilityConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        target.pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
            // Pin the published compilation so tests can use the build's current Kotlin version.
            target.tasks.named<KotlinJvmCompile>("compileKotlin") {
                compilerOptions {
                    apiVersion.set(KotlinVersion.KOTLIN_2_4)
                    languageVersion.set(KotlinVersion.KOTLIN_2_4)
                }
            }
        }
    }
}
