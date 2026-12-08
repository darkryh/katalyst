package io.github.darkryh.katalyst.gradle

import io.github.darkryh.katalyst.aot.KatalystAotCompiler
import io.github.darkryh.katalyst.aot.RootsMode
import io.github.darkryh.katalyst.discovery.model.ArchiveSeal
import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.attributes.Usage
import org.gradle.api.plugins.JavaApplication
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.jvm.tasks.Jar
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.jvm.toolchain.JavaToolchainService
import java.io.File
import java.util.Properties
import java.util.zip.ZipFile

/** Adds post-compile AOT linking to an existing JVM application build. */
class KatalystAotPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        target.pluginManager.withPlugin("application") {
            val main = target.extensions.getByType(SourceSetContainer::class.java).getByName(SourceSet.MAIN_SOURCE_SET_NAME)
            val runtime = target.configurations.named(main.runtimeClasspathConfigurationName)
            val java = target.extensions.getByType(JavaPluginExtension::class.java)
            val launcher = target.extensions.getByType(JavaToolchainService::class.java).launcherFor(java.toolchain)
            // Optional modules ship a descriptor in their runtime jar naming their build-side companion. The companions
            // are resolved into this isolated configuration (never the application's classpath) and run in a worker
            // class loader by the linker. A missing companion only means that module uses its dynamic path.
            val companions: Provider<List<String>> = target.provider { ContributorDescriptors.companions(runtime.get().files) }
            val contributors = target.configurations.create("katalystAotContributors") { configuration ->
                configuration.isCanBeConsumed = false
                configuration.isCanBeResolved = true
                configuration.isVisible = false
                configuration.description = "Build-side AOT companions of the optional modules on the runtime classpath."
                configuration.attributes.attribute(Usage.USAGE_ATTRIBUTE, target.objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
                configuration.dependencies.addAllLater(companions.map { coordinates ->
                    coordinates.map { target.dependencies.create(it) }
                })
            }
            val launch = target.extensions.getByType(JavaApplication::class.java)
            val extension = target.extensions.create("katalyst", KatalystAotExtension::class.java)
            target.extensions.add("katalystAot", extension)
            extension.scanPackages.unsetConvention()
            extension.testPlans.convention(
                target.providers.gradleProperty("katalyst.aot.testPlans").map { it.toBoolean() }.orElse(false),
            )
            val task = target.tasks.register("katalystAot", KatalystAotTask::class.java) { generator ->
                generator.group = "build"
                generator.description = "Links the Katalyst boot plan and emits JVM call sites."
                generator.applicationClasses.from(main.output.classesDirs)
                generator.runtimeArtifacts.from(runtime)
                generator.runtimeOrder.set(runtime.map { configuration -> configuration.files.map(File::getName) })
                generator.contributorClasspath.from(contributors.incoming.artifactView { it.isLenient = true }.files)
                generator.contributorCoordinates.set(companions)
                generator.useToolchain(launcher)
                generator.planDirectory.set(target.layout.buildDirectory.dir("generated/katalyst/aot/main"))
                generator.graphFile.set(target.layout.buildDirectory.file("katalyst/katalyst-graph.json"))
                generator.rootsMode.set("SINGLE_VIEW")
                generator.mainClass.set(launch.mainClass)
                generator.scanPackages.set(extension.scanPackages)
                generator.scanPackages.unsetConvention()
            }
            val planOutput = task.flatMap { it.planDirectory }
            registerTestPlan(target, extension, main, contributors, companions, launcher)
            // Only the production entry points receive the plan. Test classpaths continue to use
            // the unmodified main source set output plus their own classes and dependencies.
            target.tasks.named(main.jarTaskName, Jar::class.java) { it.from(planOutput) }
            target.tasks.named("run", JavaExec::class.java) {
                it.classpath = target.files(main.output, planOutput, runtime)
            }
            // A Shadow (fat jar) archive is recognised without any user configuration: the plan goes into it
            // and, once the archive is final, it is sealed (or the reason it cannot be is recorded in it).
            val planDirectory = target.layout.buildDirectory.dir("generated/katalyst/aot/main").get().asFile
            target.tasks.withType(Jar::class.java).configureEach { archive ->
                if (archive.javaClass.name.contains("ShadowJar")) {
                    archive.from(planOutput)
                    archive.doLast(SealFatArchive(planDirectory))
                }
            }
        }
    }
}

/** Settings for Katalyst application linking. */
abstract class KatalystAotExtension {
    /**
     * Exact production scan roots. Set this when the linker cannot infer the final application DSL call.
     * The final DSL roots must match this declaration.
     */
    abstract val scanPackages: ListProperty<String>

    /**
     * Opt in to a boot plan for the `test` source set (default false; `-Pkatalyst.aot.testPlans=true` also enables it).
     * Test bootstraps then use the plan when it is valid for the test classpath and fall back to runtime discovery
     * otherwise.
     */
    abstract val testPlans: Property<Boolean>
}

/**
 * The opt-in plan of the `test` source set: linked from the effective test runtime classpath (test classes, main
 * classes, every dependency), written to its own directory, and put at the front of the test classpath only. The
 * production plan and its entry points are untouched.
 */
private fun registerTestPlan(
    target: Project, extension: KatalystAotExtension, main: SourceSet, contributors: org.gradle.api.artifacts.Configuration,
    companions: Provider<List<String>>, launcher: Provider<JavaLauncher>,
) {
    val sourceSets = target.extensions.getByType(SourceSetContainer::class.java)
    val test = sourceSets.findByName(SourceSet.TEST_SOURCE_SET_NAME) ?: return
    val outputs = test.output + main.output
    val dependencies = test.runtimeClasspath - outputs
    val planDirectory = target.layout.buildDirectory.dir("generated/katalyst/aot/test")
    val task = target.tasks.register("katalystAotTest", KatalystAotTask::class.java) { generator ->
        generator.group = "verification"
        generator.description = "Links an opt-in Katalyst boot plan for the test classpath."
        generator.applicationClasses.from(test.output.classesDirs, main.output.classesDirs)
        generator.runtimeArtifacts.from(dependencies)
        generator.runtimeOrder.set(target.provider { dependencies.files.map(File::getName) })
        generator.contributorClasspath.from(contributors.incoming.artifactView { it.isLenient = true }.files)
        generator.contributorCoordinates.set(companions)
        generator.useToolchain(launcher)
        generator.planDirectory.set(planDirectory)
        generator.graphFile.set(target.layout.buildDirectory.file("katalyst/katalyst-test-graph.json"))
        generator.rootsMode.set("UNION")
        generator.scanPackages.unsetConvention()
    }
    target.afterEvaluate {
        if (!extension.testPlans.get()) return@afterEvaluate
        target.tasks.withType(org.gradle.api.tasks.testing.Test::class.java).matching { it.name == "test" }.configureEach { testTask ->
            testTask.classpath = target.files(task.flatMap { it.planDirectory }) + testTask.classpath
            testTask.systemProperty("katalyst.aot.test.plans", "true")
        }
    }
}

/** Runs as the last action of the shadow archive task so the archive's recorded outputs include the seal. */
private class SealFatArchive(private val planDirectory: File) : Action<Task> {
    override fun execute(task: Task) {
        val archive = (task as AbstractArchiveTask).archiveFile.get().asFile
        val started = System.nanoTime()
        val result = ArchiveSeal.seal(archive, planDirectory)
        if (result == "sealed") {
            task.logger.lifecycle("Katalyst AOT: {} sealed for the AOT boot path ({} ms)", archive.name,
                (System.nanoTime() - started) / 1_000_000)
        } else {
            task.logger.warn("Katalyst AOT: {} {}; the application will use runtime discovery", archive.name, result)
        }
    }
}

/**
 * Cacheable: every input that influences the plan is declared. Application classes are fingerprinted as a classpath
 * (content, not timestamps or locations). Runtime artifacts are fingerprinted by file name and exact bytes, because
 * the seal records each dependency jar's name, length and central-directory checksum; their order is a separate
 * input because the plan's classpath order is part of discovery.
 */
@CacheableTask
abstract class KatalystAotTask : DefaultTask() {
    @get:Classpath abstract val applicationClasses: ConfigurableFileCollection
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY) abstract val runtimeArtifacts: ConfigurableFileCollection
    @get:Input abstract val runtimeOrder: ListProperty<String>
    /** The companions of the optional modules on the runtime classpath; their bytes are part of the cache key. */
    @get:Classpath abstract val contributorClasspath: ConfigurableFileCollection
    @get:Input abstract val contributorCoordinates: ListProperty<String>
    @get:Input abstract val javaVersion: Property<Int>
    /** Exact platform class facts are part of the cache key, independent of the installation path. */
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val platformImage: RegularFileProperty
    @get:Input abstract val jdkIdentity: Property<String>
    @get:Internal abstract val platformHome: DirectoryProperty

    internal fun useToolchain(launcher: Provider<JavaLauncher>) {
        javaVersion.set(launcher.map { it.metadata.languageVersion.asInt() })
        jdkIdentity.set(launcher.map { "${it.metadata.vendor} ${it.metadata.jvmVersion}" })
        platformHome.set(launcher.map { it.metadata.installationPath })
        platformImage.set(platformHome.file("lib/modules"))
    }
    /** `SINGLE_VIEW` for the application (one literal `scanPackages` view) or `UNION` for a test source set. */
    @get:Input abstract val rootsMode: Property<String>
    @get:Input @get:Optional abstract val mainClass: Property<String>
    @get:Input @get:Optional abstract val scanPackages: ListProperty<String>
    @get:OutputDirectory abstract val planDirectory: DirectoryProperty
    @get:OutputFile abstract val graphFile: RegularFileProperty

    @TaskAction
    fun link() {
        val started = System.nanoTime()
        val result = KatalystAotCompiler.generate(
            applicationClasses.files.toList(), runtimeArtifacts.files.toList(), javaVersion.get(),
            planDirectory.get().asFile, graphFile.get().asFile, contributorClasspath.files.toList(),
            RootsMode.valueOf(rootsMode.getOrElse("SINGLE_VIEW")), scanPackages.orNull, mainClass.orNull, platformHome.get().asFile,
        )
        logger.lifecycle("Katalyst AOT: {} ({} ms)", result, (System.nanoTime() - started) / 1_000_000)
    }
}

/** Reads the `META-INF/katalyst/aot-contributor.properties` descriptors of the resolved runtime artifacts. */
internal object ContributorDescriptors {
    private const val DESCRIPTOR = "META-INF/katalyst/aot-contributor.properties"
    private const val SUPPORTED_SPI = "1"

    /** Companion coordinates (`group:artifact:version`) of every optional module whose descriptor this plugin understands. */
    fun companions(runtime: Collection<File>): List<String> = runtime.asSequence()
        .filter { it.isFile && it.name.endsWith(".jar") }
        .mapNotNull { jar ->
            runCatching {
                ZipFile(jar).use { zip ->
                    zip.getEntry(DESCRIPTOR)?.let { entry ->
                        Properties().apply { zip.getInputStream(entry).use(::load) }
                    }
                }
            }.getOrNull()
        }
        .filter { it.getProperty("spi") == SUPPORTED_SPI }
        .mapNotNull { it.getProperty("companion")?.trim()?.takeIf(String::isNotEmpty) }
        .distinct()
        .sorted()
        .toList()
}
