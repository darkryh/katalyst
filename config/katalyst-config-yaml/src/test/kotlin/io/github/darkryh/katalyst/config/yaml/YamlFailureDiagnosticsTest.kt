package io.github.darkryh.katalyst.config.yaml

import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.di.config.KatalystCommandLineConfig
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Configuration failures name the file and position but never echo the document, which may hold secrets. */
class YamlFailureDiagnosticsTest {
    @TempDir
    lateinit var directory: Path

    private val fixture by lazy { LaunchFixture(directory) }
    private val secret = "example-secret-7f3a"

    private fun Throwable.chain(): List<Throwable> = generateSequence(this) { it.cause }.toList()

    private fun assertSafe(error: Throwable) {
        for (link in error.chain()) {
            assertFalse(secret in link.toString(), "${link::class.simpleName} leaks the secret: ${link.message}")
            assertFalse(link.javaClass.name.startsWith("org.yaml"), "raw parser exception retained: ${link.javaClass.name}")
        }
    }

    // Pins finding 4: SnakeYAML's message quotes the source line, and Katalyst copied it into the exception and kept the parser exception as the cause.
    @Test
    fun `a malformed external file reports file line and column without its content`() {
        fixture.packaged("application.yaml", "ktor:\n  deployment:\n    port: 8080\n")
        val file = fixture.external("application.yaml", "app:\n  name: ok\ndatabase: {password: $secret, : broken}\n")

        fixture.launch {
            val provider = assertFailsWith<ConfigException> { YamlConfigurationSource() }
            val engine = assertFailsWith<ConfigException> {
                KatalystCommandLineConfig.prepare(emptyArray(), force = false)
            }
            for (error in listOf(provider, engine)) {
                assertSafe(error)
                val message = error.chain().joinToString(" | ") { it.message.orEmpty() }
                assertContains(message, file.toString())
                assertContains(message, "line 3")
                assertContains(message, "column ")
            }
        }
    }

    // Pins finding 4 for the packaged location and for scanner (not only parser) failures.
    @Test
    fun `malformed packaged files and quoted scalars are reported without their content`() {
        fixture.packaged("application.yaml", "database:\n  password: \"$secret\n  url: x\n")

        fixture.launch(useExternal = false) {
            val error = assertFailsWith<ConfigException> { YamlConfigurationSource() }
            assertSafe(error)
            assertContains(error.chain().joinToString(" | ") { it.message.orEmpty() }, "classpath:application.yaml")
        }
    }

    // Pins finding 13: the whole file was read before any size limit applied.
    @Test
    fun `an external file above the size limit is rejected by path`() {
        fixture.packaged("application.yaml", "")
        val limit = YamlParser.MAX_DOCUMENT_SIZE
        val file = fixture.external("application.yaml", "# " + "x".repeat(limit))

        fixture.launch {
            val error = assertFailsWith<ConfigException> { YamlProfileLoader().loadConfiguration() }
            assertContains(error.message.orEmpty(), file.toString())
            assertContains(error.message.orEmpty(), "$limit byte limit")
            assertEquals(limit + 2L, Files.size(file))
        }
    }

    @Test
    fun `an external file exactly at the size limit is accepted`() {
        fixture.packaged("application.yaml", "")
        fixture.external("application.yaml", "#" + "x".repeat(YamlParser.MAX_DOCUMENT_SIZE - 1))

        fixture.launch { assertTrue(YamlProfileLoader().loadConfiguration().isEmpty()) }
    }

    @Test
    fun `a packaged resource above the size limit is rejected by resource name`() {
        fixture.packaged("application.yaml", "# " + "x".repeat(YamlParser.MAX_DOCUMENT_SIZE))

        fixture.launch(useExternal = false) {
            val error = assertFailsWith<ConfigException> { YamlProfileLoader().loadConfiguration() }
            assertContains(assertNotNull(error.message), "classpath:application.yaml")
        }
    }
}
