package io.github.darkryh.katalyst.gradle

import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.application.CreateStartScripts
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

/** Settings for the optional HotSpot AOT cache of the installed application. */
abstract class KatalystAotCache {
    /** Adds AOT cache support to the start scripts and registers an explicit training task. Defaults to false. */
    abstract val enabled: Property<Boolean>

    /** Additional JVM arguments for the training launch, after the application's defaults. */
    abstract val trainingJvmArgs: ListProperty<String>

    /** Application arguments for the training launch. */
    abstract val trainingArgs: ListProperty<String>

    /** Environment overrides for the training launch, typically pointing at an isolated database. */
    abstract val trainingEnvironment: MapProperty<String, String>

    /** Maximum time for startup, shutdown and archive creation, in seconds. Defaults to 120. */
    abstract val timeoutSeconds: Property<Long>

    init {
        enabled.convention(false)
        timeoutSeconds.convention(120L)
    }
}

private const val ARCHIVE = "app.aot"
private const val ARCHIVE_DIR = "aot-cache"
private const val READY_PROPERTY = "katalyst.aot-cache.ready-file"
private val JVM_ENVIRONMENT = listOf("JDK_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_AOT_VM_OPTIONS")

internal fun wireAotCache(target: Project, extension: KatalystAotCache, launcher: Provider<JavaLauncher>) {
    val scripts = target.tasks.named("startScripts", CreateStartScripts::class.java)
    scripts.configure { it.doLast(AddAotCacheOptions()) }

    val install = target.tasks.named("installDist", Sync::class.java)
    val distribution = target.layout.dir(install.map { it.destinationDir })
    val jars = scripts.map { it.classpath!!.files.map(File::getName) }

    target.tasks.register("trainKatalystAotCache", TrainAotCache::class.java) { task ->
        task.group = "application"
        task.description = "Boots the qualified installed application through readiness to train an AOT cache."
        task.dependsOn(install)
        task.launcher.set(launcher)
        task.mainClass.set(scripts.flatMap { it.mainClass })
        task.distribution.set(distribution)
        task.jarNames.set(jars)
        task.classpath.from(distribution.zip(jars) { directory, names -> names.map { directory.file("lib/$it") } })
        task.archiveDirectory.set(distribution.map { it.dir(ARCHIVE_DIR) })
        task.workingDirectory.set(target.layout.projectDirectory)
        task.jvmArgs.set(scripts.map { it.defaultJvmOpts?.toList().orEmpty() })
        task.jvmArgs.addAll(extension.trainingJvmArgs)
        task.appArgs.set(extension.trainingArgs)
        task.trainingEnvironment.set(extension.trainingEnvironment)
        task.timeoutSeconds.set(extension.timeoutSeconds)
        task.platform.set("${System.getProperty("os.name")} ${System.getProperty("os.arch")}")
        JVM_ENVIRONMENT.forEach { name ->
            task.jvmEnvironment.put(name, target.providers.environmentVariable(name).orElse(""))
        }
    }
}

private class AddAotCacheOptions : Action<Task> {
    override fun execute(task: Task) {
        val scripts = task as CreateStartScripts
        val unix = scripts.unixScript.readText()
        val unixLaunch = "exec \"\$JAVACMD\" \"\$@\""
        check(unix.lineSequence().any { it == unixLaunch }) { "Unsupported Unix start script for AOT cache" }
        scripts.unixScript.writeText(unix.replace(unixLaunch, """
            if [ -r "${'$'}APP_HOME/$ARCHIVE_DIR/$ARCHIVE" ]; then
                set -- "-XX:AOTMode=auto" "-XX:AOTCache=${'$'}APP_HOME/$ARCHIVE_DIR/$ARCHIVE" "${'$'}@"
            fi
            $unixLaunch
        """.trimIndent()))

        val windows = scripts.windowsScript.readText()
        val windowsLaunch = """"%JAVA_EXE%" %DEFAULT_JVM_OPTS%"""
        val launchUpdated = """"%JAVA_EXE%" %KATALYST_AOT_CACHE_OPTS% %DEFAULT_JVM_OPTS%"""
        val marker = ":execute"
        check(marker in windows && windowsLaunch in windows) { "Unsupported Windows start script for AOT cache" }
        val newline = if ("\r\n" in windows) "\r\n" else "\n"
        val options = listOf(
            marker,
            "set KATALYST_AOT_CACHE_OPTS=",
            """if exist "%APP_HOME%\$ARCHIVE_DIR\$ARCHIVE" set KATALYST_AOT_CACHE_OPTS=-XX:AOTMode=auto "-XX:AOTCache=%APP_HOME%\$ARCHIVE_DIR\$ARCHIVE"""",
        ).joinToString(newline)
        scripts.windowsScript.writeText(windows.replace(marker, options).replace(windowsLaunch, launchUpdated))
    }
}

/** Trains an archive with the same qualified JARs, order, entry point and toolchain as the installed launch. */
@DisableCachingByDefault(because = "HotSpot archives depend on the training VM and the installed JAR metadata")
abstract class TrainAotCache : DefaultTask() {
    @get:Nested
    abstract val launcher: Property<JavaLauncher>

    @get:Internal
    abstract val distribution: DirectoryProperty

    @get:Internal
    abstract val workingDirectory: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val classpath: ConfigurableFileCollection

    @get:Input
    abstract val jarNames: ListProperty<String>

    @get:Input
    abstract val mainClass: Property<String>

    @get:Input
    abstract val jvmArgs: ListProperty<String>

    @get:Input
    abstract val appArgs: ListProperty<String>

    @get:Input
    abstract val jvmEnvironment: MapProperty<String, String>

    @get:Input
    abstract val trainingEnvironment: MapProperty<String, String>

    @get:Input
    abstract val timeoutSeconds: Property<Long>

    @get:Input
    abstract val platform: Property<String>

    @get:Input
    val jdkIdentity: List<String>
        get() = launcher.get().metadata.let { listOf(it.vendor, it.javaRuntimeVersion, it.jvmVersion) }

    @get:Input
    val installedClasspath: List<String>
        get() = installedJars().map(File::getCanonicalPath)

    // HotSpot also checks timestamps. Gradle's file content inputs alone can consider copied JARs unchanged.
    @get:Input
    val jarTimestamps: List<Long>
        get() = installedJars().map(File::lastModified)

    @get:OutputDirectory
    abstract val archiveDirectory: DirectoryProperty

    @TaskAction
    fun train() {
        val java = launcher.get()
        require(java.metadata.languageVersion.asInt() >= 25) { "AOT cache training requires JDK 25 or newer" }
        val timeout = timeoutSeconds.get()
        require(timeout > 0) { "AOT cache training timeout must be positive" }
        val jars = installedJars()
        check(jars.isNotEmpty() && jars.all { it.isFile && it.extension.equals("jar", true) }) {
            "AOT cache training needs an installed classpath of JAR files"
        }
        val output = archiveDirectory.get().asFile.apply { mkdirs() }
        val staging = Files.createTempDirectory(output.toPath(), "training-").toFile()
        val archive = staging.resolve(ARCHIVE)
        val ready = staging.resolve("ready")
        val log = temporaryDir.resolve("training.log")
        try {
            val command = listOf(java.executablePath.asFile.path) + jvmArgs.get() + listOf(
                "-XX:AOTCacheOutput=${archive.path}", "-D$READY_PROPERTY=${ready.path}",
                "-cp", jars.joinToString(File.pathSeparator) { it.path }, mainClass.get(),
            ) + appArgs.get()
            val process = ProcessBuilder(command)
                .directory(workingDirectory.get().asFile)
                .redirectErrorStream(true)
                .redirectOutput(log)
                .apply { environment().putAll(trainingEnvironment.get()) }
                .start()
            try {
                if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
                    throw GradleException("AOT cache training timed out after $timeout seconds. See $log")
                }
                check(process.exitValue() == 0 && ready.isFile && archive.length() > 0L) {
                    "AOT cache training must complete Katalyst readiness and exit with an archive. See $log"
                }
            } finally {
                if (process.isAlive) {
                    process.descendants().forEach { it.destroyForcibly() }
                    process.destroyForcibly()
                    process.waitFor(5, TimeUnit.SECONDS)
                }
            }
            val key = archiveKey(jars)
            Files.move(archive.toPath(), output.resolve(ARCHIVE).toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            output.resolve("app.key").writeText("$key\n")
            logger.lifecycle("Katalyst JVM AOT cache: trained {} ({})", output.resolve(ARCHIVE), key)
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun installedJars(): List<File> {
        val lib = distribution.get().asFile.resolve("lib")
        return jarNames.get().map(lib::resolve)
    }

    private fun archiveKey(jars: List<File>): String {
        val key = MessageDigest.getInstance("SHA-256")
        fun add(value: String) {
            key.update(value.toByteArray(Charsets.UTF_8))
            key.update(0)
        }

        (listOf(platform.get(), mainClass.get()) + jdkIdentity).forEach(::add)
        jvmArgs.get().forEach(::add)
        for (name in JVM_ENVIRONMENT) {
            add(name)
            add(trainingEnvironment.get()[name] ?: jvmEnvironment.get().getValue(name))
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        for (jar in jars) {
            add(jar.canonicalPath)
            add(jar.lastModified().toString())
            jar.inputStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            key.update(digest.digest())
        }
        return HexFormat.of().formatHex(key.digest())
    }
}
