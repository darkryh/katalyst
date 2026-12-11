package io.github.darkryh.katalyst.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.named
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

/** Sets compiler defaults for framework modules and the compatibility level for published JVM code. */
class KotlinCompatibilityConventionPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
            project.extensions.configure<KotlinJvmProjectExtension> {
                target.compilations.configureEach {
                    val dependencies = project.configurations.named(compileDependencyConfigurationName)
                    val internalApiOptIn = dependencies.map { configuration ->
                        // The compiler warns when the opt-in marker itself is missing. Some
                        // modules only depend on core in tests, and others sit below core.
                        val hasCore = project.path == ":katalyst-core" ||
                            configuration.allDependencies.withType(ProjectDependency::class.java)
                                .any { it.path == ":katalyst-core" }
                        if (hasCore) listOf("io.github.darkryh.katalyst.core.annotation.KatalystInternalApi")
                        else emptyList()
                    }
                    compileTaskProvider.configure {
                        compilerOptions.optIn.addAll(internalApiOptIn)
                    }
                }
            }

            // Pin the published compilation so tests can use the build's current Kotlin version.
            project.tasks.named<KotlinJvmCompile>("compileKotlin") {
                compilerOptions {
                    apiVersion.set(KotlinVersion.KOTLIN_2_4)
                    languageVersion.set(KotlinVersion.KOTLIN_2_4)
                }
            }
        }
    }
}
