package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.config.yaml.YamlConfigurationSource
import io.github.darkryh.katalyst.config.yaml.enableYamlConfiguration
import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.core.di.get
import io.github.darkryh.katalyst.di.katalystApplication
import io.github.darkryh.katalyst.koin.KoinBeanEngine
import io.github.darkryh.katalyst.ktor.engine.cio.CioServer
import io.github.darkryh.katalyst.ktor.engine.jetty.JettyServer
import io.github.darkryh.katalyst.ktor.engine.netty.NettyServer
import katalyst.ditest.yaml.YamlSecretProbe
import io.ktor.server.application.ApplicationStarting
import io.ktor.server.application.ServerReady
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YamlRequiredPlaceholderBootTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `Netty starts with launch replacements and installs the default YAML provider`() = launch("netty")

    @Test
    fun `Jetty starts with launch replacements and installs the supplied YAML provider`() = launch("jetty")

    @Test
    fun `CIO starts with launch replacements and installs the default YAML provider`() = launch("cio")

    @Test
    fun `an application with an unreplaced required port fails to boot`() = launch("missing")

    private fun launch(scenario: String) {
        val missing = generateSequence("KATALYST_BOOT_TEST_UNSET") { "${it}_" }
            .filter { System.getProperty(it) == null && System.getenv(it) == null }.take(2).toList()
        val packaged = Files.createDirectory(directory.resolve("packaged"))
        Files.writeString(packaged.resolve("application.yaml"), """
            ktor:
              deployment:
                host: 127.0.0.1
                port: "${'$'}{${missing[0]}}"
                shutdownGracePeriod: 100
                shutdownTimeout: 1000
                connectionGroupSize: 1
                workerGroupSize: 1
                callGroupSize: 1
                maxInitialLineLength: 4096
                maxHeaderSize: 8192
                maxChunkSize: 8192
                connectionIdleTimeoutMs: 45000
            app:
              secret: "${'$'}{${missing[1]}}"
        """.trimIndent())

        // The linked boot requires the system classloader and the Gradle worker entry first.
        val java = File(System.getProperty("java.home"), "bin/java").path
        val classpath = System.getProperty("java.class.path") + File.pathSeparator + packaged
        val output = directory.resolve("boot.log")
        val command = ProcessBuilder(
            java, "-cp", classpath, "${javaClass.packageName}.YamlRequiredPlaceholderBootTestKt", scenario, missing[0],
        ).directory(directory.toFile()).redirectErrorStream(true).redirectOutput(output.toFile())
        command.environment().apply {
            remove("KATALYST_PROFILE")
            remove("KATALYST_CONFIG_DIR")
        }
        val process = command.start()
        try {
            assertTrue(process.waitFor(60, SECONDS), "Boot timed out:\n${Files.readString(output)}")
            assertEquals(0, process.exitValue(), Files.readString(output))
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(5, SECONDS)
            }
        }
    }
}

fun main(args: Array<String>) {
    val (scenario, variable) = args
    when (scenario) {
        "netty" -> boot(NettyServer::build, variable = variable)
        "jetty" -> boot(JettyServer::build, explicitSource = true, variable = variable)
        "cio" -> boot(CioServer::build, variable = variable)
        "missing" -> {
            val error = assertFailsWith<ConfigException> {
                katalystApplication {
                    features { enableYamlConfiguration() }
                    engine(NettyServer)
                    beanEngine(KoinBeanEngine)
                }
            }
            assertMissingPort(error, variable)
            assertNull(BootstrapArgsHolder.current())
        }
        else -> error("Unknown test scenario '$scenario'")
    }
}

private fun boot(
    newEngine: () -> EmbeddedServer<ApplicationEngine, ApplicationEngine.Configuration>,
    explicitSource: Boolean = false,
    variable: String,
) {
    val ready = CompletableFuture<EmbeddedServer<ApplicationEngine, ApplicationEngine.Configuration>>()
    val finished = CompletableFuture<Unit>()
    val launch = thread(name = "yaml-placeholder-boot", isDaemon = true) {
        runCatching {
            katalystApplication(arrayOf("-port=0", "-P:app.secret=from-cli")) {
                features {
                    if (explicitSource) enableYamlConfiguration(YamlConfigurationSource())
                    else enableYamlConfiguration()
                }
                val server = newEngine()
                engine(server)
                beanEngine(KoinBeanEngine)
                scanPackages("katalyst.ditest.yaml")
                server.monitor.subscribe(ApplicationStarting) {
                    server.monitor.subscribe(ServerReady) { ready.complete(server) }
                }
            }
            assertNull(BootstrapArgsHolder.current())
            assertMissingPort(assertFailsWith<ConfigException> { YamlConfigurationSource() }, variable)
        }.fold(
            { finished.complete(Unit) },
            { error ->
                ready.completeExceptionally(error)
                finished.completeExceptionally(error)
            },
        )
    }
    try {
        val server = ready.get(30, SECONDS)
        val port = runBlocking { withTimeout(5_000) { server.engine.resolvedConnectors().single().port } }
        assertTrue(port > 0)
        val provider = KatalystContainerProvider.current().get<YamlSecretProbe>().configuration
        assertEquals("from-cli", provider.getString("app.secret"))
        assertEquals(0, provider.getInt("ktor.deployment.port"))
    } finally {
        if (!ready.isCompletedExceptionally) {
            if (ready.isDone) ready.get().stop() else launch.interrupt()
        }
        launch.join(30_000)
    }
    finished.get(5, SECONDS)
}

private fun assertMissingPort(error: ConfigException, variable: String) {
    val message = error.message.orEmpty()
    assertContains(message, variable)
    assertContains(message, "ktor.deployment.port")
    assertContains(message, "application.yaml")
}
