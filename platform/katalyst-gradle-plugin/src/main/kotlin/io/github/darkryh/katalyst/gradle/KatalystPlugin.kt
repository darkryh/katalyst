package io.github.darkryh.katalyst.gradle

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

/**
 * The Katalyst convention plugin (`id("io.github.darkryh.katalyst")`).
 *
 * It applies the build plugins a Katalyst application always needs so the consumer's build script
 * stays free of third-party plugins:
 *  - `org.jetbrains.kotlin.jvm` — the project is Kotlin/JVM.
 *  - `org.jetbrains.kotlin.plugin.serialization` — `@Serializable` DTOs used with Ktor content
 *    negotiation (a compiler plugin, which can only be delivered through a Gradle plugin).
 *  - `application` — the `run`/distribution tasks for the app's `main` (skipped when `java-library` is already
 *    applied: a library module gets test plans only, no application wiring).
 *  - `io.github.darkryh.katalyst.aot` — links the boot plan of the launch and of every `Test` task.
 *
 * It deliberately does NOT add dependencies: the consumer declares the Katalyst BOM plus the
 * katalyst-* starters (which transitively provide Ktor, Exposed, Koin, etc.), so Ktor and Exposed
 * never appear in a consumer build — neither as a plugin nor as an explicit library.
 */
class KatalystPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        target.applyKatalystJvmPlugins(library = false)
    }
}

internal fun Project.applyKatalystJvmPlugins(library: Boolean) {
    with(pluginManager) {
        apply("org.jetbrains.kotlin.jvm")
        apply("org.jetbrains.kotlin.plugin.serialization")
        when {
            library -> apply("java-library")
            !hasPlugin("java-library") -> apply("application")
        }
        apply("io.github.darkryh.katalyst.aot")
    }

    // Match the framework bytecode the consumer links against.
    extensions.getByType(KotlinJvmProjectExtension::class.java).jvmToolchain(25)
}
