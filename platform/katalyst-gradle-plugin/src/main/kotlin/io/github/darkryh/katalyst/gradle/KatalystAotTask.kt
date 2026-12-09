package io.github.darkryh.katalyst.gradle

import io.github.darkryh.katalyst.aot.KatalystAotCompiler
import io.github.darkryh.katalyst.aot.RootsMode
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.jvm.toolchain.JavaLauncher
import java.io.File
import java.util.Properties
import java.util.zip.ZipFile

/**
 * Links one launch (production) or one `Test` task's classpath (tests) and writes the plan directory.
 *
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
    /** The companions of the optional modules on the linked classpath; their bytes are part of the cache key. */
    @get:Classpath abstract val contributorClasspath: ConfigurableFileCollection
    @get:Input abstract val contributorCoordinates: ListProperty<String>
    /** Feature version of the JVM that launches the linked classpath (the toolchain, not Gradle's own JVM). */
    @get:Input abstract val javaVersion: Property<Int>
    /** Exact platform class facts are part of the cache key, independent of the installation path. */
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val platformImage: RegularFileProperty
    @get:Input abstract val jdkIdentity: Property<String>
    @get:Internal abstract val platformHome: DirectoryProperty
    /** `SINGLE_VIEW` for a production launch (one literal `scanPackages` view) or `UNION` for a test task. */
    @get:Input abstract val rootsMode: Property<String>
    @get:Input @get:Optional abstract val mainClass: Property<String>
    /** The declared roots. Absent for a production launch means "infer"; absent for a test task means the default coverage. */
    @get:Input @get:Optional abstract val scanPackages: ListProperty<String>
    @get:OutputDirectory abstract val planDirectory: DirectoryProperty
    @get:OutputFile abstract val graphFile: RegularFileProperty

    internal fun useToolchain(launcher: Provider<JavaLauncher>) {
        javaVersion.set(launcher.map { it.metadata.languageVersion.asInt() })
        jdkIdentity.set(launcher.map { "${it.metadata.vendor} ${it.metadata.jvmVersion}" })
        platformHome.set(launcher.map { it.metadata.installationPath })
        platformImage.set(platformHome.file("lib/modules"))
    }

    @TaskAction
    fun link() {
        val started = System.nanoTime()
        val mode = RootsMode.valueOf(rootsMode.getOrElse("SINGLE_VIEW"))
        val classes = applicationClasses.files.toList()
        val roots = scanPackages.orNull ?: if (mode == RootsMode.UNION) TestCoverage.packages(classes) else null
        val result = KatalystAotCompiler.generate(
            classes, runtimeArtifacts.files.toList(), javaVersion.get(),
            planDirectory.get().asFile, graphFile.get().asFile, contributorClasspath.files.toList(),
            mode, roots, mainClass.orNull, platformHome.get().asFile,
        )
        logger.lifecycle("Katalyst AOT: {} ({} ms)", result, (System.nanoTime() - started) / 1_000_000)
    }
}

/** The packages a test plan covers when the build does not declare `testScanPackages`. */
internal object TestCoverage {
    /** Distinct packages of the classes in [directories], reduced to the ancestors that cover the rest. */
    fun packages(directories: Collection<File>): List<String> {
        val all = sortedSetOf<String>()
        for (root in directories.filter(File::isDirectory)) {
            root.walkTopDown().filter { it.isFile && it.name.endsWith(".class") && it.name != "module-info.class" }.forEach {
                val directory = it.parentFile.relativeTo(root).invariantSeparatorsPath
                if (directory.isNotEmpty() && !directory.startsWith("META-INF")) all += directory.replace('/', '.')
            }
        }
        return all.filter { candidate -> all.none { it != candidate && candidate.startsWith("$it.") } }
    }
}

/** Reads the `META-INF/katalyst/aot-contributor.properties` descriptors of the resolved artifacts. */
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
