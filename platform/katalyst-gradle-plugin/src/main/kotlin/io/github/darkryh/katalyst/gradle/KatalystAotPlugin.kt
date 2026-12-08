package io.github.darkryh.katalyst.gradle

import io.github.darkryh.katalyst.aot.KatalystAotCompiler
import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.TaskAction
import org.gradle.jvm.tasks.Jar
import org.gradle.work.DisableCachingByDefault

/** Adds post-compile AOT linking to an existing JVM application build. */
class KatalystAotPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        target.pluginManager.withPlugin("application") {
            val main = target.extensions.getByType(SourceSetContainer::class.java).getByName(SourceSet.MAIN_SOURCE_SET_NAME)
            val runtime = target.configurations.named(main.runtimeClasspathConfigurationName)
            val java = target.extensions.getByType(JavaPluginExtension::class.java)
            val task = target.tasks.register("katalystAot", KatalystAotTask::class.java) { generator ->
                generator.group = "build"
                generator.description = "Links the Katalyst boot plan and emits JVM call sites."
                generator.applicationClasses.from(main.output.classesDirs, target.tasks.named(main.processResourcesTaskName))
                generator.runtimeArtifacts.from(runtime)
                generator.javaVersion.set(java.toolchain.languageVersion.map { it.asInt() }.orElse(21))
                generator.planDirectory.set(target.layout.buildDirectory.dir("generated/katalyst/aot/main"))
                generator.graphFile.set(target.layout.buildDirectory.file("katalyst/katalyst-graph.json"))
            }
            val planOutput = task.flatMap { it.planDirectory }
            // Only the production entry points receive the plan. Test classpaths continue to use
            // the unmodified main source set output plus their own classes and dependencies.
            target.tasks.named(main.jarTaskName, Jar::class.java) { it.from(planOutput) }
            target.tasks.named("run", JavaExec::class.java) {
                it.classpath = target.files(main.output, planOutput, runtime)
            }
        }
    }
}

@DisableCachingByDefault(because = "The prototype preserves physical archive entry order for runtime parity")
abstract class KatalystAotTask : DefaultTask() {
    @get:Classpath abstract val applicationClasses: ConfigurableFileCollection
    @get:Classpath abstract val runtimeArtifacts: ConfigurableFileCollection
    @get:Input abstract val javaVersion: Property<Int>
    @get:OutputDirectory abstract val planDirectory: DirectoryProperty
    @get:OutputFile abstract val graphFile: RegularFileProperty

    @TaskAction
    fun link() {
        val result = KatalystAotCompiler.generate(
            applicationClasses.files.toList(), runtimeArtifacts.files.toList(), javaVersion.get(),
            planDirectory.get().asFile, graphFile.get().asFile,
        )
        logger.lifecycle("Katalyst AOT: {}", result)
    }
}
