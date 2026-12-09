package io.github.darkryh.katalyst.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Usage
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.FileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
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
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.process.ExecOperations
import java.io.File
import java.util.concurrent.Callable
import java.util.zip.ZipFile
import javax.inject.Inject

/**
 * `io.github.darkryh.katalyst.conventions.test-plans`: gives this repository's own test suites the plan every
 * Katalyst boot requires. The Katalyst Gradle plugin depends on the linker and so cannot be applied inside the build
 * that produces the linker; this convention reaches the same linker through its command line instead.
 *
 * For the module's `test` source set it links every package present in the test and main class outputs over the
 * test runtime class path (`katalystTestPlan`), puts the resulting plan directory first on the class path of every
 * `Test` task, and runs those tasks in strict mode: a boot that finds no usable plan fails instead of falling back.
 * Packages that live outside the module's own outputs (fixtures owned by another module) are named with
 * `katalystTestPlans { extraRoots("com.example.fixtures") }`.
 */
class TestPlansConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        val extension = target.extensions.create("katalystTestPlans", KatalystTestPlansExtension::class.java)
        target.pluginManager.withPlugin("java") { wire(target, extension) }
    }

    private fun wire(target: Project, extension: KatalystTestPlansExtension) {
        val sourceSets = target.extensions.getByType(SourceSetContainer::class.java)
        val main = sourceSets.getByName(SourceSet.MAIN_SOURCE_SET_NAME)
        val test = sourceSets.getByName(SourceSet.TEST_SOURCE_SET_NAME)
        val java = target.extensions.getByType(JavaPluginExtension::class.java)
        val launcher = target.extensions.getByType(JavaToolchainService::class.java).launcherFor(java.toolchain)

        fun tool(name: String, description: String, vararg projects: String): Configuration =
            target.configurations.create(name).also { configuration ->
                configuration.isCanBeConsumed = false
                configuration.isCanBeResolved = true
                configuration.isVisible = false
                configuration.description = description
                configuration.attributes.attribute(Usage.USAGE_ATTRIBUTE, target.objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
                projects.forEach { path -> configuration.dependencies.add(target.dependencies.project(mapOf("path" to path))) }
            }

        val linker = tool("katalystAotLinker", "The Katalyst linker command line used to link test plans.", ":katalyst-aot")
        val contributors = tool(
            "katalystAotContributors", "Build-side AOT companions of the optional modules a test runtime carries.",
            ":katalyst-scheduler-aot",
        )

        val own = test.output + main.output
        // `benchmarkTest` and `loadTest` reuse the `test` task's class path lazily, so they already see its plan.
        val sharing = setOf("benchmarkTest", "loadTest")
        // No fallback: a boot that does not find its plan is a build problem, not a reason to scan.
        target.tasks.withType(Test::class.java).configureEach { systemProperty("katalyst.aot.strict", "true") }
        // Every suite a build script declares gets the plan of its own launch layout, so tasks are added once all exist.
        target.afterEvaluate {
            target.tasks.withType(Test::class.java).names.filter { it !in sharing }.forEach { suiteName ->
                link(target, target.tasks.named(suiteName, Test::class.java).get(), extension, own, main, test, linker, contributors, launcher)
            }
        }
    }

    private fun link(
        target: Project, suite: Test, extension: KatalystTestPlansExtension, own: FileCollection, main: SourceSet,
        test: SourceSet, linker: Configuration, contributors: Configuration, launcher: Provider<JavaLauncher>,
    ) {
        run {
            val launch = suite.classpath
            // The module's own outputs lead the launch; everything after them is a dependency, whatever form
            // (directory or jar) Gradle resolved it to. The plan is linked for exactly this layout.
            val application = target.files(Callable { own.files.let { outputs -> launch.files.takeWhile { it in outputs } } })
            val runtime = target.files(Callable { launch.files.drop(application.files.size) })
            val taskName = if (suite.name == "test") "katalystTestPlan" else "katalystTestPlan" + suite.name.replaceFirstChar(Char::uppercase)
            val plan = target.tasks.register(taskName, LinkTestPlanTask::class.java) {
                val task = this
                task.group = "verification"
                task.description = "Links the Katalyst boot plan of the ${suite.name} task's class path."
                // The launch's file collections carry the producing tasks (compilation, resources, project jars).
                task.dependsOn(launch)
                task.applicationClasses.from(application)
                task.coverageClasses.from(main.output.classesDirs, test.output.classesDirs)
                task.runtimeArtifacts.from(runtime)
                task.runtimeOrder.set(target.provider { runtime.files.map(File::getName) })
                task.linkerClasspath.from(linker)
                task.contributorClasspath.from(contributors)
                task.extraRoots.set(extension.roots)
                task.excludedRoots.set(extension.excluded)
                task.javaVersion.set(launcher.map { it.metadata.languageVersion.asInt() })
                task.jdkIdentity.set(launcher.map { "${it.metadata.vendor} ${it.metadata.jvmVersion}" })
                task.javaExecutable.set(launcher.map { it.executablePath.asFile.absolutePath })
                task.platformHome.set(launcher.map { it.metadata.installationPath })
                task.platformImage.set(task.platformHome.file("lib/modules"))
                task.planDirectory.set(target.layout.buildDirectory.dir("generated/katalyst/aot/$taskName"))
                task.graphFile.set(target.layout.buildDirectory.file("katalyst/$taskName-graph.json"))
            }
            suite.classpath = target.files(plan.flatMap { it.planDirectory }) + launch
        }
    }
}

/** Configuration of [TestPlansConventionPlugin]. */
abstract class KatalystTestPlansExtension {
    /** Scan roots added to the packages derived from the module's own test and main outputs. */
    abstract val roots: ListProperty<String>

    /**
     * Packages (with their sub-packages) left out of the derived coverage: fixtures that are deliberately
     * unlinkable, which belong in linker-diagnostic tests. They must live in their own top-level package.
     */
    abstract val excluded: ListProperty<String>

    /** Excludes deliberately unlinkable fixture packages from the linked coverage. */
    fun excludeRoots(vararg packages: String) {
        excluded.addAll(packages.toList())
    }

    /** Adds packages (including their sub-packages) that tests of this module scan but that it does not own. */
    fun extraRoots(vararg packages: String) {
        roots.addAll(packages.toList())
    }
}

/**
 * Runs the linker command line over one test runtime. Every input that shapes the plan is declared: application
 * classes by content, dependency jars by name and exact bytes (the plan's seal records each jar), their order, the
 * linker and contributors themselves, the roots and the JDK whose runtime image supplies platform class facts.
 */
@CacheableTask
abstract class LinkTestPlanTask @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:Classpath abstract val applicationClasses: ConfigurableFileCollection
    /** Class directories whose packages are covered even when the launch reaches them through a jar. */
    @get:Classpath abstract val coverageClasses: ConfigurableFileCollection
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY) abstract val runtimeArtifacts: ConfigurableFileCollection
    @get:Input abstract val runtimeOrder: ListProperty<String>
    @get:Classpath abstract val linkerClasspath: ConfigurableFileCollection
    @get:Classpath abstract val contributorClasspath: ConfigurableFileCollection
    @get:Input abstract val extraRoots: ListProperty<String>
    @get:Input abstract val excludedRoots: ListProperty<String>
    @get:Input abstract val javaVersion: Property<Int>
    @get:Input abstract val jdkIdentity: Property<String>
    @get:Input abstract val javaExecutable: Property<String>
    @get:Internal abstract val platformHome: DirectoryProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val platformImage: RegularFileProperty
    @get:OutputDirectory abstract val planDirectory: DirectoryProperty
    @get:OutputFile abstract val graphFile: RegularFileProperty

    @TaskAction
    fun link() {
        val runtime = runtimeArtifacts.files.toList()
        // Only a runtime that carries an optional module's descriptor needs that module's companion.
        val contributing = runtime.any { it.isFile && it.name.endsWith(".jar") && hasContributorDescriptor(it) }
        val arguments = buildList {
            add("--mode=test")
            add("--derive-roots")
            extraRoots.get().takeIf { it.isNotEmpty() }?.let { add("--roots=${it.joinToString(",")}") }
            excludedRoots.get().takeIf { it.isNotEmpty() }?.let { add("--exclude-roots=${it.joinToString(",")}") }
            add("--java-feature=${javaVersion.get()}")
            add("--platform-home=${platformHome.get().asFile.absolutePath}")
            applicationClasses.files.forEach { add("--application=${it.absolutePath}") }
            coverageClasses.files.forEach { add("--packages-of=${it.absolutePath}") }
            runtime.forEach { add("--classpath=${it.absolutePath}") }
            if (contributing) contributorClasspath.files.forEach { add("--contributors=${it.absolutePath}") }
            add("--out=${planDirectory.get().asFile.absolutePath}")
            add("--graph=${graphFile.get().asFile.absolutePath}")
        }
        val argumentFile = temporaryDir.resolve("linker.args").apply { writeText(arguments.joinToString("\n", postfix = "\n")) }
        val started = System.nanoTime()
        exec.javaexec {
            val spec = this
            spec.executable = javaExecutable.get()
            spec.classpath = linkerClasspath
            spec.mainClass.set("io.github.darkryh.katalyst.aot.KatalystAotCli")
            spec.args("@${argumentFile.absolutePath}")
        }
        logger.lifecycle("Katalyst test plan for {} ({} ms)", path, (System.nanoTime() - started) / 1_000_000)
    }

    private fun hasContributorDescriptor(jar: File): Boolean = runCatching {
        ZipFile(jar).use { it.getEntry("META-INF/katalyst/aot-contributor.properties") != null }
    }.getOrDefault(false)
}
