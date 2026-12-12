package io.github.darkryh.katalyst.config.yaml

import io.github.darkryh.katalyst.di.config.KatalystCommandLineConfig
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Runs a real JVM with `KATALYST_PROFILE` in its environment, which the test JVM cannot change,
 * to compare what the DI provider and the Ktor engine select.
 */
class ProfileSelectionTest {
    @TempDir
    lateinit var directory: Path

    // Pins finding 12: a blank `katalyst.profile` selected no profile for the provider but `prod` for the engine.
    @Test
    fun `a blank katalyst profile property falls back to the environment for every consumer`() {
        val fixture = LaunchFixture(directory)
        fixture.packaged("application.yaml", "ktor:\n  deployment:\n    port: 8080\n")
        fixture.packaged("application-prod.yaml", "onlyInProd: true\n")

        val output = probe(fixture, "-Dkatalyst.profile=", environment = "prod")

        assertEquals(
            listOf("provider.profile=prod", "provider.onlyInProd=true", "engine.onlyInProd=true"),
            output,
        )
    }

    private fun probe(fixture: LaunchFixture, vararg flags: String, environment: String): List<String> {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val classpath = fixture.classpath.toString() + File.pathSeparator + System.getProperty("java.class.path")
        val process = ProcessBuilder(java, *flags, "-cp", classpath, "${ProfileSelectionTest::class.java.name}Kt")
            .redirectErrorStream(true)
            .apply { environment()["KATALYST_PROFILE"] = environment }
            .start()
        val finished = process.waitFor(60, TimeUnit.SECONDS)
        val output = process.inputStream.bufferedReader().readText()
        check(finished && process.exitValue() == 0) { "probe failed (finished=$finished):\n$output" }
        return output.lines().filter { it.startsWith("provider.") || it.startsWith("engine.") }
    }
}

fun main() {
    val provider = YamlConfigurationSource()
    val engine = KatalystCommandLineConfig.prepare(emptyArray(), force = false)
    println("provider.profile=${provider.sourceDiagnostics().profile}")
    println("provider.onlyInProd=${provider.hasKey("onlyInProd")}")
    println("engine.onlyInProd=${engine.environment.config.propertyOrNull("onlyInProd") != null}")
}
