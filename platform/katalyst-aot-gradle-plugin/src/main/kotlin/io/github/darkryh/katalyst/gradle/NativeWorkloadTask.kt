package io.github.darkryh.katalyst.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.concurrent.TimeUnit

/** A workload is an observation of a live system, never a cacheable transformation. */
@DisableCachingByDefault(because = "Starts a local application and runs a user workload")
internal abstract class NativeWorkloadTask : DefaultTask() {
    @get:Internal abstract val executable: RegularFileProperty
    @get:Internal abstract val runtimeArgs: ListProperty<String>
    @get:Internal abstract val workload: Property<NativeWorkload>
    @get:Internal abstract val measure: Property<Boolean>
    @get:OutputFile @get:Optional abstract val profile: RegularFileProperty
    @get:OutputFile abstract val report: RegularFileProperty

    init {
        doNotTrackState("Always exercise the actual binary and service dependencies")
    }

    @TaskAction
    fun runWorkload() {
        val output = profile.orNull?.asFile
        val result = report.get().asFile
        output?.let { Files.deleteIfExists(it.toPath()) }
        Files.deleteIfExists(result.toPath())
        val launch = workload.get()
        val endpoint = localEndpoint(launch.readinessUrl.orNull)
        val driver = launch.command.get()
        val latency = launch.http.takeIf { measure.get() }
        require(driver.isNotEmpty() || latency != null) { "Configure a command or latency workload for $name" }
        require(driver.isEmpty() || driver.first().isNotBlank()) { "Empty workload command" }
        val args = runtimeArgs.get() + launch.args.get()
        require(args.none { it.startsWith("-XX:ProfilesDumpFile=") }) { "Katalyst manages ProfilesDumpFile" }
        val startup = launch.startupSeconds.get()
        val timeout = launch.timeoutSeconds.get()
        val shutdown = launch.shutdownSeconds.get()
        require(startup > 0 && timeout > 0 && shutdown > 0) { "Workload timeouts must be positive" }
        val directory = launch.workingDirectory.get().asFile
        require(directory.isDirectory) { "Missing workload directory: $directory" }
        val pending = output?.let { temporaryDir.resolve("pending.iprof").also { file -> Files.deleteIfExists(file.toPath()) } }
        val dump = pending?.let { listOf("-XX:ProfilesDumpFile=${it.absolutePath}") }.orEmpty()
        val command = listOf(executable.get().asFile.absolutePath) + dump + args
        val origin = endpoint.resolve("/").toString().removeSuffix("/")
        val probe = latency?.let { LatencyProbe(it, origin) }
        check(!listening(endpoint)) { "Readiness port ${endpoint.port} is already in use" }
        HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofSeconds(1)).build().use { client ->
            val app = start(command, directory, launch.environment.get())
            try {
                awaitReady(client, app, endpoint, startup)
                if (driver.isNotEmpty()) {
                    val environment = launch.commandEnvironment.get() + ("KATALYST_BASE_URL" to origin)
                    runDriver(start(driver, directory, environment), app, timeout)
                }
                probe?.run(client, result)
                check(app.isAlive) { "Native application exited during the workload" }
            } finally {
                client.shutdownNow()
                stop(app, shutdown)
            }
            check(app.exitValue() in setOf(0, 143)) { "Native application failed on shutdown (exit ${app.exitValue()})" }
        }
        if (pending != null) {
            validateProfile(pending)
            output.parentFile.mkdirs()
            Files.move(pending.toPath(), output.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        if (probe == null) {
            result.parentFile.mkdirs()
            result.writeText("""{"commandPassed":true}""")
        }
    }
}

internal fun localEndpoint(value: String?): URI {
    val uri = URI(requireNotNull(value) { "Set readinessUrl to a loopback HTTP URL with an explicit port" })
    require(uri.scheme == "http" && uri.host in setOf("127.0.0.1", "[::1]", "localhost") &&
        uri.port in 1..65535 && uri.userInfo == null && uri.fragment == null
    ) { "readinessUrl must use loopback HTTP with an explicit port and no credentials or fragment" }
    return uri
}

private fun listening(endpoint: URI) = Socket().use {
    try {
        it.connect(InetSocketAddress(endpoint.host, endpoint.port), 500)
        true
    } catch (_: java.net.ConnectException) {
        false
    }
}

private fun start(command: List<String>, directory: File, environment: Map<String, String>): Process =
    ProcessBuilder(command).directory(directory).apply {
        environment().putAll(environment)
        redirectOutput(ProcessBuilder.Redirect.INHERIT)
        redirectError(ProcessBuilder.Redirect.INHERIT)
    }.start().also { it.outputStream.close() }

private fun awaitReady(client: HttpClient, app: Process, endpoint: URI, seconds: Int) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds.toLong())
    while (System.nanoTime() < deadline) {
        check(app.isAlive) { "Native application exited before readiness (exit ${app.exitValue()})" }
        val remaining = (deadline - System.nanoTime()).coerceIn(1, 1_000_000_000)
        val request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofNanos(remaining)).GET().build()
        try {
            if (client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() in 200..299) return
        } catch (_: java.io.IOException) {
            // The listener may not have bound its port yet.
        }
        Thread.sleep(100)
    }
    error("Native application did not become ready in $seconds seconds")
}

private fun runDriver(driver: Process, app: Process, seconds: Int) {
    try {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds.toLong())
        while (!driver.waitFor(100, TimeUnit.MILLISECONDS)) {
            check(app.isAlive) { "Native application exited during the workload command" }
            check(System.nanoTime() < deadline) { "Workload command timed out after $seconds seconds" }
        }
        check(driver.exitValue() == 0) { "Workload command failed with exit ${driver.exitValue()}" }
    } finally {
        if (driver.isAlive) stop(driver, 3)
    }
}

private fun stop(process: Process, seconds: Int) {
    val children = process.descendants().toList()
    try {
        process.destroy()
        check(process.waitFor(seconds.toLong(), TimeUnit.SECONDS)) { "Process did not stop within $seconds seconds" }
    } finally {
        children.filter { it.isAlive }.forEach { it.destroyForcibly() }
        if (process.isAlive) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
    }
}
