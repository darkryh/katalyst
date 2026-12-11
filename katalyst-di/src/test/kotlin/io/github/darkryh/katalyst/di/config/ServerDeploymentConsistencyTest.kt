package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.config.yaml.YamlConfigurationSource
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/** The deployment the application sees is exactly the connector the Ktor engine binds. */
class ServerDeploymentConsistencyTest {
    @TempDir
    lateinit var directory: Path

    private val logger = LoggerFactory.getLogger(ServerDeploymentConsistencyTest::class.java)

    private val deployment = """
        ktor:
          deployment:
            host: 127.0.0.1
            port: 8412
            shutdownGracePeriod: 1000
            shutdownTimeout: 5000
            connectionGroupSize: 2
            workerGroupSize: 4
            callGroupSize: 8
            maxInitialLineLength: 4096
            maxHeaderSize: 8192
            maxChunkSize: 8192
            connectionIdleTimeoutMs: 45000
    """.trimIndent()

    private fun launch(properties: Map<String, String> = emptyMap(), block: () -> Unit) {
        val settings = mapOf("katalyst.config.dir" to directory.toString(), "katalyst.profile" to null) + properties
        val previous = settings.keys.associateWith(System::getProperty)
        fun apply(values: Map<String, String?>) = values.forEach { (key, value) ->
            if (value == null) System.clearProperty(key) else System.setProperty(key, value)
        }
        try {
            apply(settings)
            block()
        } finally {
            apply(previous)
        }
    }

    private fun resolve(vararg arguments: String): Pair<ServerDeploymentConfiguration, Pair<String, Int>> {
        val args = arrayOf(*arguments)
        val resolved = ServerConfigurationResolver(BootstrapArgs.parse(args), logger) { YamlConfigurationSource() }
            .resolveDeployment()
        val connector = KatalystCommandLineConfig.prepare(args, force = false).engineConfig.connectors.single()
        return resolved to (connector.host to connector.port)
    }

    // Pins finding 11: with an explicit -config the engine binds Ktor's default host while DI took the YAML provider's host.
    @Test
    fun `deployment follows the engine when an explicit config file omits the host`() {
        Files.writeString(directory.resolve("application.yaml"), deployment)
        val explicit = Files.writeString(directory.resolve("explicit.yaml"), "ktor:\n  deployment:\n    port: 8414\n")

        launch {
            val (resolved, bound) = resolve("-config=$explicit")
            assertEquals("0.0.0.0" to 8414, bound)
            assertEquals(bound, resolved.host to resolved.port)
        }
    }

    // Pins finding 11: `-port` changed the connector while deployment still read the YAML port.
    @Test
    fun `deployment follows the engine for -port and -host options`() {
        Files.writeString(directory.resolve("application.yaml"), deployment)

        launch {
            val (resolved, bound) = resolve("-port=9000", "-host=localhost")
            assertEquals("localhost" to 9000, bound)
            assertEquals(bound, resolved.host to resolved.port)
        }
    }

    // Pins finding 11: without arguments DI ignored a JVM port property that the engine honors.
    @Test
    fun `deployment follows the engine for a JVM port property without arguments`() {
        Files.writeString(directory.resolve("application.yaml"), deployment)

        launch(mapOf("ktor.deployment.port" to "9000")) {
            val (resolved, bound) = resolve()
            assertEquals("127.0.0.1" to 9000, bound)
            assertEquals(bound, resolved.host to resolved.port)
        }
    }

    // Pins finding 11: Ktor recognizes only `-config=`, so another option that starts with `-config` must keep the layers.
    @Test
    fun `an option that only starts with -config keeps the external layer`() {
        Files.writeString(directory.resolve("application.yaml"), deployment)

        launch {
            val (resolved, bound) = resolve("-configExtra=ignored")
            assertEquals("127.0.0.1" to 8412, bound)
            assertEquals(bound, resolved.host to resolved.port)
        }
    }
}
