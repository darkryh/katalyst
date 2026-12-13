package io.github.darkryh.katalyst.gradle

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** The framework runtime a fixture links against: project artifacts listed by the plugin's own build. */
internal object Runtime {
    private val directory = File(checkNotNull(System.getProperty("katalyst.fixture.directory")) { "fixture directory" })
    val nativePlugin = directory.resolve("native.txt").readText().split(File.pathSeparator).map(::File)
    val main: List<String> = directory.resolve("runtime.txt").readLines().filter(String::isNotBlank)
    val testing: List<String> = directory.resolve("testing.txt").readLines().filter(String::isNotBlank)
    val scheduler: List<String> = directory.resolve("scheduler.txt").readLines().filter(String::isNotBlank)
    private val companion = directory.resolve("companion.txt").readLines()

    /** A local Maven repository holding the scheduler's build-side companion, the way a published one is resolved. */
    val companionRepository: File by lazy {
        val version = companion[0]
        val root = Files.createTempDirectory("katalyst-companion").toFile()
        val module = root.resolve("io/github/darkryh/katalyst/katalyst-scheduler-aot/$version").apply { mkdirs() }
        File(companion[1]).copyTo(module.resolve("katalyst-scheduler-aot-$version.jar"))
        module.resolve("katalyst-scheduler-aot-$version.pom").writeText(
            """<project><modelVersion>4.0.0</modelVersion><groupId>io.github.darkryh.katalyst</groupId>""" +
                """<artifactId>katalyst-scheduler-aot</artifactId><version>$version</version></project>""",
        )
        root
    }
    val testKitDir = File(checkNotNull(System.getProperty("katalyst.fixture.testKitDir")))
    val shadowVersion = checkNotNull(System.getProperty("katalyst.fixture.shadowVersion"))
    val junitVersion = checkNotNull(System.getProperty("katalyst.fixture.junitVersion"))
    val readOnlyDependencyCache = checkNotNull(System.getProperty("katalyst.fixture.readOnlyDependencyCache"))

    fun files(paths: List<String>): String = paths.joinToString(", ") { "\"${it.replace("\\", "\\\\")}\"" }
}

/** The result of launching a built application. */
internal data class Launch(val exitCode: Int, val output: String) {
    /** The log lines worth reading when an assertion fails: no DEBUG noise, last part only. */
    val summary: String get() = output.lines().filterNot { " DEBUG " in it }.takeLast(40).joinToString("\n")
}

/** A throw-away Gradle build with the plugin under test, or a project within that build. */
internal class Fixture(val directory: File, private val buildCache: File? = null) {
    fun file(path: String): File = directory.resolve(path)

    fun includeProjects(vararg names: String): Fixture =
        write("settings.gradle.kts", Sources.SETTINGS.trimIndent() + "\ninclude(${Runtime.files(names.toList())})")

    fun project(name: String, build: String): Fixture =
        Fixture(file(name)).write("build.gradle.kts", build)

    /** The same project at another location, without build outputs: what a build-cache relocation looks like. */
    fun relocated(name: String): Fixture {
        val copy = Files.createTempDirectory("katalyst-fixture-$name").toFile()
        directory.walkTopDown().onEnter { it.name != "build" && it.name != ".gradle" && it.name != ".kotlin" }
            .filter(File::isFile).forEach { it.copyTo(copy.resolve(it.relativeTo(directory)), overwrite = true) }
        return Fixture(copy, buildCache).also { it.withNativePlugin = withNativePlugin }
    }

    fun write(path: String, content: String): Fixture {
        file(path).apply { parentFile.mkdirs() }.writeText(content.trimIndent() + "\n")
        return this
    }

    var withNativePlugin = false

    private fun runner(arguments: Array<out String>): GradleRunner = GradleRunner.create()
        .withProjectDir(directory)
        .withPluginClasspath()
        .apply { if (withNativePlugin) withPluginClasspath(pluginClasspath + Runtime.nativePlugin) }
        .withTestKitDir(Runtime.testKitDir)
        .withEnvironment(System.getenv() + ("GRADLE_RO_DEP_CACHE" to Runtime.readOnlyDependencyCache))
        .withArguments(buildList {
            addAll(arguments)
            add("--console=plain")
            // Nested builds read dependencies from the outer build's read-only cache and never use the network.
            add("--offline")
            add("--stacktrace")
            add("--warning-mode=fail")
            // TestKit's nested build has its own worker pool alongside the outer build.
            add("--max-workers=3")
            System.getenv("KATALYST_FIXTURE_DEBUG_CACHE")?.let { add("-Dorg.gradle.caching.debug=true") }
            add("-Dorg.gradle.jvmargs=-Xmx1g")
            buildCache?.let { add("--build-cache"); add("-Dkatalyst.fixture.buildCache=${it.absolutePath}") }
        })
        .forwardOutput()

    /** TestKit includes the fixture path, arguments, and captured output in unexpected build failures. */
    fun build(vararg arguments: String): BuildResult = runner(arguments).build()

    /** Lists the tasks that exist for [name]; the build fails when the task is absent. */
    fun hasTask(name: String): Boolean =
        build("tasks", "--all").output.lines().any { it == name || it.startsWith("$name - ") }

    /** The classpath of the installed start script, in the order the script launches it. */
    fun installedClasspath(): List<File> {
        val script = file("build/install/fixture-app/bin/fixture-app").readLines()
        val line = script.first { it.startsWith("CLASSPATH=") }.removePrefix("CLASSPATH=")
        return line.split(':').map { file("build/install/fixture-app/" + it.removePrefix("\$APP_HOME/")) }
    }

    /** Requires the task to fail for the expected reason and reports all output if it fails differently. */
    fun fail(task: String, expectedOutput: String, vararg additionalOutput: String): BuildResult {
        val result = runner(task.split(' ').toTypedArray()).buildAndFail()
        val output = result.output
        for (expected in listOf(expectedOutput, *additionalOutput)) {
            if (expected !in output) {
                throw AssertionError("Gradle fixture '$directory' failed running '$task' without the expected text '$expected'.\n\n$output")
            }
        }
        return result
    }

    /** Runs an installed or packaged application to completion; the fixture application exits after its boot. */
    fun launch(vararg command: String, environment: Map<String, String> = emptyMap()): Launch {
        val process = ProcessBuilder(*command)
            .directory(directory)
            .redirectErrorStream(true)
            .apply {
                environment()["FIXTURE_EXIT"] = "true"
                environment()["SERVER_HOST"] = "127.0.0.1"
                environment()["SERVER_PORT"] = java.net.ServerSocket(0).use { it.localPort }.toString()
                environment().putAll(environment)
            }
            .start()
        val output = StringBuilder()
        val reader = Thread { process.inputStream.bufferedReader().forEachLine { output.appendLine(it) } }.apply { start() }
        if (!process.waitFor(90, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(2_000)
            error("application did not exit: $output")
        }
        reader.join(5_000)
        return Launch(process.exitValue(), output.toString())
    }

    companion object {
        fun create(name: String, buildCache: File? = null): Fixture {
            val root = Files.createTempDirectory("katalyst-fixture-$name").toFile()
            return Fixture(root, buildCache)
        }
    }
}

internal object Sources {
    val SETTINGS = """
        rootProject.name = "fixture-app"
        dependencyResolutionManagement {
            repositories {
                maven { url = uri(${Runtime.files(listOf(Runtime.companionRepository.absolutePath))}) }
                mavenCentral()
            }
        }
        buildCache {
            local {
                directory = providers.systemProperty("katalyst.fixture.buildCache").map { file(it) }.orNull
                isEnabled = directory != null
            }
        }
    """

    /** An application whose `main` boots Katalyst, creates [Greeter] through the plan and exits when asked to. */
    const val APP = """
        package fixture.app

        import io.github.darkryh.katalyst.core.component.Component
        import io.github.darkryh.katalyst.config.yaml.enableYamlConfiguration
        import io.github.darkryh.katalyst.di.feature.enableServerTuning
        import io.github.darkryh.katalyst.di.katalystApplication
        import io.github.darkryh.katalyst.koin.KoinBeanEngine
        import io.github.darkryh.katalyst.ktor.engine.cio.CioServer
        import kotlin.system.exitProcess

        class Greeter : Component {
            init {
                println("FIXTURE_GREETER_CREATED")
                if (System.getenv("FIXTURE_EXIT") == "true") {
                    Thread { Thread.sleep(500); exitProcess(0) }.apply { isDaemon = true }.start()
                }
            }
        }

        fun main(args: Array<String>) = katalystApplication(args) {
            engine(CioServer)
            beanEngine(KoinBeanEngine)
            features {
                enableYamlConfiguration()
                enableServerTuning()
            }
            database { fromConfiguration() }
            scanPackages("fixture.app")
        }
    """

    const val APPLICATION_YAML = """
        ktor:
          deployment:
            host: ${'$'}{SERVER_HOST:127.0.0.1}
            port: ${'$'}{SERVER_PORT:18999}
            shutdownGracePeriod: 100
            shutdownTimeout: 1000
            connectionGroupSize: 2
            workerGroupSize: 2
            callGroupSize: 2
            maxInitialLineLength: 4096
            maxHeaderSize: 8192
            maxChunkSize: 8192
            connectionIdleTimeoutMs: 180000
        database:
          url: jdbc:h2:mem:fixture;MODE=PostgreSQL;DB_CLOSE_DELAY=-1
          driver: org.h2.Driver
          username: sa
          password: ""
    """

    /** A suite booting the test environment through the plan. */
    fun suiteTest(
        `package`: String, name: String, scan: String, bean: String = "fixture.app.Greeter", vararg additionalScans: String,
    ) = """
        package $`package`

        import io.github.darkryh.katalyst.testing.core.katalystTestEnvironment
        import kotlin.test.Test
        import kotlin.test.assertNotNull

        class $name {
            @Test
            fun `boots through the generated plan`() {
                katalystTestEnvironment { scan(${Runtime.files(listOf(scan) + additionalScans)}) }.use { environment ->
                    assertNotNull(environment.get<$bean>())
                }
            }
        }
    """
}

/** Build script for an application fixture. */
internal fun applicationBuild(extra: String = "", pluginExtra: String = "", testDependencies: Boolean = true): String = """
    plugins {
        id("io.github.darkryh.katalyst")
        $pluginExtra
    }
    group = "fixture"
    version = "1.0"
    application { mainClass = "fixture.app.MainKt" }
    dependencies {
        implementation(files(${Runtime.files(Runtime.main)}))
        ${if (testDependencies) "testImplementation(files(${Runtime.files(Runtime.testing)}))" else ""}
    }
    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging {
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            events("failed")
        }
    }
    $extra
""".trimIndent()

/** Sources of a second launch of the same module. */
internal object WorkerSources {
    const val WORKER = """
        package fixture.worker

        import io.github.darkryh.katalyst.core.component.Component
        import io.github.darkryh.katalyst.config.yaml.enableYamlConfiguration
        import io.github.darkryh.katalyst.di.feature.enableServerTuning
        import io.github.darkryh.katalyst.di.katalystApplication
        import io.github.darkryh.katalyst.koin.KoinBeanEngine
        import io.github.darkryh.katalyst.ktor.engine.cio.CioServer
        import kotlin.system.exitProcess

        class Worker : Component {
            init {
                println("FIXTURE_WORKER_CREATED")
                if (System.getenv("FIXTURE_EXIT") == "true") {
                    Thread { Thread.sleep(500); exitProcess(0) }.apply { isDaemon = true }.start()
                }
            }
        }

        fun main(args: Array<String>) = katalystApplication(args) {
            engine(CioServer)
            beanEngine(KoinBeanEngine)
            features {
                enableYamlConfiguration()
                enableServerTuning()
            }
            database { fromConfiguration() }
            scanPackages("fixture.worker")
        }
    """
}
