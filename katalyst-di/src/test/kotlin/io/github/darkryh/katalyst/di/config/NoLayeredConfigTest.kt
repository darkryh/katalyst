package io.github.darkryh.katalyst.di.config

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A loader without a layered configuration, or an explicit `-config=` option, adds no file layer of Katalyst's own. */
class NoLayeredConfigTest {
    @TempDir
    lateinit var directory: Path

    // Pins that a missing layered configuration contributes nothing: the engine starts from the arguments and Ktor's defaults only.
    @Test
    fun `without a layered configuration Katalyst adds no file layer`() {
        Files.writeString(directory.resolve("application.yaml"), "ktor:\n  deployment:\n    port: 8412\napp:\n  name: external\n")
        val previous = System.getProperty("katalyst.config.dir")
        try {
            System.setProperty("katalyst.config.dir", directory.toString())

            val config = KatalystCommandLineConfig.build(arrayOf("-port=8500"), layered = null, force = false)

            assertEquals(8500, config.engineConfig.connectors.single().port)
            assertNull(config.environment.config.propertyOrNull("app.name"))
        } finally {
            if (previous == null) System.clearProperty("katalyst.config.dir") else System.setProperty("katalyst.config.dir", previous)
        }
    }
}
