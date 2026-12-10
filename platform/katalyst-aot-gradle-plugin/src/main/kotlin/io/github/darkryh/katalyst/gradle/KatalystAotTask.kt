package io.github.darkryh.katalyst.gradle

import io.github.darkryh.katalyst.aot.KatalystAotCompiler
import io.github.darkryh.katalyst.aot.RootsMode
import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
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
import java.util.jar.JarFile
import java.util.zip.ZipFile

/**
 * Links the classpath of a production launch, test suite, or tool and writes the plan directory.
 *
 * Cacheable: every input that influences the plan is declared. Application classes are fingerprinted as a classpath
 * (content, not timestamps or locations). Runtime artifacts are fingerprinted by file name and exact bytes, because
 * the seal records the dependency jars' exact archive signatures. The relative paths of directory contents and the
 * ordered dependency labels also affect the plan.
 */
@CacheableTask
abstract class KatalystAotTask : DefaultTask() {
    @get:Classpath abstract val applicationClasses: ConfigurableFileCollection
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val runtimeArtifacts: ConfigurableFileCollection
    @get:Input abstract val runtimeOrder: ListProperty<String>
    @get:Input
    internal val dependencyLabels: List<String>
        get() = runtimeArtifacts.files.filter(File::exists).map(ClasspathSeal::dependencyLabel)
    /** Project artifacts from the runtime classpath that contribute to the default test coverage. */
    @get:Classpath abstract val projectRuntimeArtifacts: ConfigurableFileCollection
    /** Gradle project path to report if a scan falls outside the linked coverage. */
    @get:Input @get:Optional abstract val testProjectPath: Property<String>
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
        val jvm = javaVersion.get()
        val roots = scanPackages.orNull ?: if (mode == RootsMode.UNION) {
            TestCoverage.packages(classes + projectRuntimeArtifacts.files, jvm)
        } else null
        val result = KatalystAotCompiler.generate(
            classes, runtimeArtifacts.files.toList(), jvm,
            planDirectory.get().asFile, graphFile.get().asFile, contributorClasspath.files.toList(),
            mode, roots, mainClass.orNull, platformHome.get().asFile, testProjectPath.orNull,
        )
        logger.lifecycle("Katalyst AOT: {} ({} ms)", result, (System.nanoTime() - started) / 1_000_000)
    }
}

/** The packages a test plan covers when the build does not declare `testScanPackages`. */
internal object TestCoverage {
    /** Distinct packages of the classes in [artifacts], reduced to the ancestors that cover the rest. */
    fun packages(artifacts: Collection<File>, javaVersion: Int): List<String> {
        val all = sortedSetOf<String>()
        fun addPackage(path: String) {
            val directory = path.substringBeforeLast('/', "")
            if (path.endsWith(".class") && path.substringAfterLast('/') != "module-info.class" &&
                directory.isNotEmpty() && !directory.startsWith("META-INF")
            ) {
                all += directory.replace('/', '.')
            }
        }
        val version = Runtime.Version.parse(javaVersion.toString())
        for (artifact in artifacts) {
            if (artifact.isDirectory) {
                artifact.walkTopDown().filter(File::isFile).forEach { addPackage(it.relativeTo(artifact).invariantSeparatorsPath) }
            } else if (artifact.isFile) {
                JarFile(artifact, false, ZipFile.OPEN_READ, version).use { jar ->
                    jar.versionedStream().use { entries -> entries.forEach { addPackage(it.name) } }
                }
            }
        }
        return all.filter { candidate -> all.none { it != candidate && candidate.startsWith("$it.") } }
    }
}

/** Tracks the discovered companion coordinates as a configuration input, even on a cold project build. */
internal abstract class ContributorDescriptors : ValueSource<List<String>, ContributorDescriptors.Parameters> {
    interface Parameters : ValueSourceParameters {
        val classpath: ConfigurableFileCollection
    }

    override fun obtain(): List<String> = parameters.classpath.files.asSequence()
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

    private companion object {
        const val DESCRIPTOR = "META-INF/katalyst/aot-contributor.properties"
        const val SUPPORTED_SPI = "1"
    }
}
