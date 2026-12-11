package io.github.darkryh.katalyst.di.config

import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ExternalServerConfigurationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `argument augmentation without an external directory keeps the original order and values`() {
        withConfiguration(configDir = "", profile = "test") {
            val args = arrayOf("-port=8413", "-P:app.name=cli")
            assertContentEquals(
                arrayOf("-config=application.yaml", "-config=application-test.yaml", *args),
                KatalystCommandLineConfig.augmentWithProfile(args),
            )
            System.setProperty("katalyst.profile", "")
            assertContentEquals(
                arrayOf("-config=application.yaml", *args),
                KatalystCommandLineConfig.augmentWithProfile(args),
            )
        }
    }

    @Test
    fun `force mode resolves deployment from automatic external YAML and honors CLI properties`() {
        Files.writeString(directory.resolve("application-local.yaml"), """
            ktor:
              deployment:
                host: localhost
                port: 8415
                shutdownGracePeriod: 1000
                shutdownTimeout: 5000
                connectionGroupSize: 2
                workerGroupSize: 4
                callGroupSize: 8
                maxInitialLineLength: 4096
                maxHeaderSize: 8192
                maxChunkSize: 8192
                connectionIdleTimeoutMs: 45000
        """.trimIndent())
        val logger = LoggerFactory.getLogger(ExternalServerConfigurationTest::class.java)
        withConfiguration(configDir = directory.toString(), profile = "local") {
            val fromFile = ServerConfigurationResolver(BootstrapArgs.parse(arrayOf("--force")), logger) {
                error("Forced mode must use CLI and file configuration")
            }
            val fromCli = ServerConfigurationResolver(
                BootstrapArgs.parse(arrayOf("--force", "-P:ktor.deployment.port=8416")), logger,
            ) { error("Forced mode must use CLI and file configuration") }

            assertEquals(8415, fromFile.resolveDeployment().port)
            assertEquals(8416, fromCli.resolveDeployment().port)

            val missing = directory.resolve("missing")
            System.setProperty("katalyst.config.dir", missing.toString())
            val failure = assertFailsWith<IllegalStateException> { fromFile.resolveDeployment() }
            assertTrue(failure.message.orEmpty().contains(missing.toString()))
        }
    }

    private fun withConfiguration(configDir: String, profile: String, block: () -> Unit) {
        val keys = listOf("katalyst.config.dir", "katalyst.profile")
        val previous = keys.associateWith(System::getProperty)
        try {
            System.setProperty("katalyst.config.dir", configDir)
            System.setProperty("katalyst.profile", profile)
            block()
        } finally {
            previous.forEach { (key, value) ->
                if (value == null) System.clearProperty(key) else System.setProperty(key, value)
            }
        }
    }
}
