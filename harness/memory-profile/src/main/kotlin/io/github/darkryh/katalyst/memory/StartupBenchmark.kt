package io.github.darkryh.katalyst.memory

import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile
import kotlin.io.path.absolutePathString
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText

internal data class StartupConfig(
    val sampleDir: Path,
    val outputRoot: Path,
    val runs: Int,
    val warmup: Int,
    val settleMillis: Long,
    val readyTimeoutSeconds: Long,
    val jvmOpts: String,
)

internal fun parseStartupArgs(args: Array<String>): StartupConfig {
    val values = args.associate { argument ->
        require(argument.startsWith("--") && '=' in argument) { "Expected --key=value, got '$argument'" }
        argument.removePrefix("--").substringBefore('=') to argument.substringAfter('=')
    }
    val cwd = Path.of("").toAbsolutePath()
    val config = StartupConfig(
        sampleDir = Path.of(requireNotNull(values["sample-dir"]) { "--sample-dir is required" }),
        outputRoot = Path.of(values["output-dir"] ?: cwd.resolve("build/startup").toString()),
        runs = values["runs"]?.toInt() ?: 20,
        warmup = values["warmup"]?.toInt() ?: 2,
        settleMillis = values["settle-ms"]?.toLong() ?: 1_000,
        readyTimeoutSeconds = values["ready-timeout-seconds"]?.toLong() ?: 120,
        jvmOpts = values["jvm-opts"].orEmpty(),
    )
    require(config.runs >= 1) { "--runs must be >= 1" }
    require(config.warmup >= 0) { "--warmup must be >= 0" }
    return config
}

/**
 * Fresh-JVM startup benchmark: launches the installed sample N times (after discarded warmups),
 * measuring wall time to the first HTTP 200 on /health, the `katalyst-phase` timing lines, and
 * heap/RSS after one settle period. Requires `publishToMavenLocal` + the sample's `installDist`
 * (the `prepareSample` Gradle task runs the latter).
 */
internal fun runStartupBenchmark(config: StartupConfig) {
    val startScript = config.sampleDir.resolve("bin/katalyst-example")
    require(startScript.exists()) { "Sample start script not found at $startScript (run prepareSample)" }

    val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
    val outDir = config.outputRoot.resolve(stamp).createDirectories()
    val logDir = outDir.resolve("logs").createDirectories()
    val logbackFile = writeLogbackOverride(config.sampleDir, outDir.resolve("logback-startup.xml"))

    val measured = mutableListOf<StartupRun>()
    val total = config.warmup + config.runs
    for (index in 1..total) {
        val isWarmup = index <= config.warmup
        val label = if (isWarmup) "warmup ${index}/${config.warmup}" else "run ${index - config.warmup}/${config.runs}"
        val logFile = logDir.resolve(if (isWarmup) "warmup-$index.log" else "run-${index - config.warmup}.log")
        val result = runOnce(config, startScript, logbackFile, logFile, index - config.warmup)
        System.err.println("startup $label: wall=${"%.0f".format(result.wallMs)} ms")
        if (!isWarmup) measured += result
    }

    outDir.resolve("runs.csv").writeText(renderRunsCsv(measured))
    outDir.resolve("summary.json").writeText(renderSummaryJson(measured, config.warmup))
    val markdown = renderSummaryMarkdown(measured, config.warmup)
    outDir.resolve("summary.md").writeText(markdown)
    println(markdown)
    println("Startup benchmark report: ${outDir.absolutePathString()}")
}

private fun runOnce(
    config: StartupConfig,
    startScript: Path,
    logbackFile: Path,
    logFile: Path,
    runNumber: Int,
): StartupRun {
    val port = ServerSocket(0).use { it.localPort }
    val javaOpts = listOf("-Dlogback.configurationFile=${logbackFile.absolutePathString()}", config.jvmOpts)
        .filter { it.isNotBlank() }.joinToString(" ")
    val builder = ProcessBuilder(startScript.absolutePathString())
        .directory(config.sampleDir.toFile())
        .redirectErrorStream(true)
        .redirectOutput(logFile.toFile())
    builder.environment().apply {
        put("JAVA_HOME", System.getProperty("java.home"))
        put("JAVA_OPTS", javaOpts)
        put("KATALYST_PROFILE", "dev")
        put("KATALYST_MEMORY_VALIDATION", "true")
        put("SERVER_HOST", "127.0.0.1")
        put("SERVER_PORT", port.toString())
    }

    val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    val base = URI.create("http://127.0.0.1:$port")
    val spawnedAt = System.nanoTime()
    val process = builder.start()
    try {
        val deadline = spawnedAt + TimeUnit.SECONDS.toNanos(config.readyTimeoutSeconds)
        var wallMs = -1.0
        while (System.nanoTime() < deadline) {
            check(process.isAlive) { "Sample exited before becoming ready; see $logFile" }
            if (httpStatus(client, base.resolve("/health")) == 200) {
                wallMs = (System.nanoTime() - spawnedAt) / 1_000_000.0
                break
            }
            Thread.sleep(20)
        }
        check(wallMs >= 0) { "Sample did not answer 200 on /health within ${config.readyTimeoutSeconds}s; see $logFile" }

        Thread.sleep(config.settleMillis)
        val heap = runCatching {
            val response = client.send(
                HttpRequest.newBuilder(base.resolve("/internal/memory-validation/telemetry")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            Regex("\"heapUsedBytes\"\\s*:\\s*(\\d+)").find(response.body())?.groupValues?.get(1)?.toLong()
        }.getOrNull() ?: -1L
        val rss = processRssKb(process.pid())

        stop(process)
        val phases = sumPhases(Files.readAllLines(logFile).asSequence())
        return StartupRun(runNumber, wallMs, heap, rss, phases)
    } finally {
        if (process.isAlive) stop(process)
    }
}

private fun stop(process: Process) {
    process.destroy()
    if (!process.waitFor(15, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        process.waitFor(5, TimeUnit.SECONDS)
    }
}

private fun httpStatus(client: HttpClient, uri: URI): Int? = try {
    client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).GET().build(),
        HttpResponse.BodyHandlers.discarding()).statusCode()
} catch (_: Exception) {
    null
}

/**
 * Builds a logback config identical to the sample's own `logback.xml` (read from its jar) plus a
 * DEBUG logger for the startup-timing category, so everything else keeps the sample's defaults.
 */
internal fun writeLogbackOverride(sampleDir: Path, target: Path): Path {
    val timingLogger = """    <logger name="io.github.darkryh.katalyst.startup.timing" level="DEBUG"/>"""
    val original = Files.list(sampleDir.resolve("lib")).use { jars ->
        jars.filter { it.fileName.toString().startsWith("katalyst-example") && it.fileName.toString().endsWith(".jar") }
            .toList()
    }.firstNotNullOfOrNull { jar ->
        JarFile(jar.toFile()).use { jarFile ->
            jarFile.getJarEntry("logback.xml")?.let { jarFile.getInputStream(it).bufferedReader().readText() }
        }
    }
    target.writeText(injectTimingLogger(original, timingLogger))
    return target
}

internal fun injectTimingLogger(original: String?, timingLogger: String): String {
    if (original != null && "</configuration>" in original) {
        return original.replace("</configuration>", "$timingLogger\n</configuration>")
    }
    return """
        <configuration>
            <appender name="STDOUT" class="ch.qos.logback.core.ConsoleAppender">
                <encoder><pattern>%d{HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n</pattern></encoder>
            </appender>
            <root level="INFO"><appender-ref ref="STDOUT"/></root>
        $timingLogger
        </configuration>
    """.trimIndent()
}
