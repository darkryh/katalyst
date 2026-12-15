package io.github.darkryh.katalyst.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.process.ExecOperations
import org.gradle.util.GradleVersion
import org.gradle.work.DisableCachingByDefault
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Properties
import javax.inject.Inject

private const val GROUP = "io.github.darkryh.katalyst"

// Both convention plugins can be applied in the same project. Gradle applies this class once.
internal class ManagedToolingPlugin : org.gradle.api.Plugin<Project> {
    override fun apply(target: Project) = target.configureManagedTooling()
}

private fun Project.configureManagedTooling() {
    val versions = Properties().apply {
        checkNotNull(KatalystPlugin::class.java.getResourceAsStream("/katalyst-tooling.properties")).use { load(it) }
    }
    val framework = versions.getProperty("framework")
    val management = extensions.getByType(KatalystAotExtension::class.java).dependencyManagement
    management.enabled.convention(providers.gradleProperty("katalyst.manageDependencies").map { it.toBooleanStrict() }.orElse(true))
    val bucket = if (pluginManager.hasPlugin("java-library")) "api" else "implementation"
    val platform = dependencies.platform("$GROUP:katalyst-bom:$framework")
    configurations.named(bucket).configure { configuration ->
        configuration.dependencies.addAllLater(management.enabled.map { if (it) listOf(platform) else emptyList() })
    }

    val toolchain = extensions.getByType(JavaPluginExtension::class.java).toolchain
    val launcher = extensions.getByType(JavaToolchainService::class.java).launcherFor(toolchain)
    val runtime = configurations.named("runtimeClasspath")
    val doctor = tasks.register("katalystDoctor", KatalystDoctor::class.java) { task ->
        task.group = "verification"
        task.description = "Checks the JVM toolchain and resolved framework versions, and probes native-image when enabled."
        task.framework.set(framework)
        task.kotlinVersion.set(versions.getProperty("kotlin"))
        task.jdk.set(launcher.map { it.metadata.languageVersion.asInt() })
        task.managed.set(management.enabled)
        task.modules.set(runtime.get().incoming.artifacts.resolvedArtifacts.map { artifacts ->
            artifacts.mapNotNull { it.id.componentIdentifier as? ModuleComponentIdentifier }
                .filter { it.group == GROUP }.map { "${it.module}:${it.version}" }.distinct().sorted()
        })
    }
    pluginManager.withPlugin("org.graalvm.buildtools.native") {
        val home = providers.environmentVariable("GRAALVM_HOME").orElse(providers.environmentVariable("JAVA_HOME"))
        doctor.configure {
            it.nativeVersion.set(versions.getProperty("nativeTools"))
            it.home.set(home)
        }
    }
}

@DisableCachingByDefault(because = "Reports the local build environment")
internal abstract class KatalystDoctor : DefaultTask() {
    @get:Input abstract val framework: Property<String>
    @get:Input abstract val kotlinVersion: Property<String>
    @get:Input abstract val jdk: Property<Int>
    @get:Input abstract val managed: Property<Boolean>
    @get:Input abstract val modules: ListProperty<String>
    @get:Optional @get:Input abstract val nativeVersion: Property<String>
    @get:Optional @get:Input abstract val home: Property<String>
    @get:Inject abstract val exec: ExecOperations

    @TaskAction
    fun diagnose() {
        logger.lifecycle("Katalyst {} | Kotlin plugin target {} | Gradle {} | JDK {}", framework.get(),
            kotlinVersion.get(), GradleVersion.current().version, jdk.get())
        check(jdk.get() >= 25) { "Katalyst requires JDK 25 or newer" }
        logger.lifecycle("Automatic BOM: {} | Resolved Katalyst modules: {}", managed.get(), modules.get().size)
        val differences = modules.get().filter { it.substringAfterLast(':') != framework.get() }
        if (differences.isNotEmpty()) logger.warn("Katalyst versions differ from the plugin: {}", differences)
        if (!nativeVersion.isPresent) return
        val binary = if (File.separatorChar == '\\') "native-image.cmd" else "native-image"
        val executable = home.orNull?.let { File(it, "bin/$binary").absolutePath } ?: binary
        val output = ByteArrayOutputStream()
        exec.exec {
            it.commandLine(executable, "--version")
            it.standardOutput = output
        }
        logger.lifecycle("Native Build Tools target {} | {}", nativeVersion.get(), output.toString().trim())
    }
}
