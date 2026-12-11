package io.github.darkryh.katalyst.di.config

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Packaged YAML keeps what Ktor itself did with the files it loaded, so applications written against that
 * behavior still start the same way. Each scenario runs in a JVM of its own because it depends on the
 * process environment and working directory.
 */
class PackagedLaunchTest {
    @TempDir
    lateinit var directory: Path

    private val packaged by lazy { Files.createDirectories(directory.resolve("classpath")) }
    private val working by lazy { Files.createDirectories(directory.resolve("working")) }
    private val external by lazy { Files.createDirectories(directory.resolve("external")) }

    /** The deployment settings the application requires besides the ones a scenario varies. */
    private val required = listOf(
        "shutdownGracePeriod" to 1000, "shutdownTimeout" to 5000, "connectionGroupSize" to 2, "workerGroupSize" to 4,
        "callGroupSize" to 8, "maxInitialLineLength" to 4096, "maxHeaderSize" to 8192, "maxChunkSize" to 8192,
        "connectionIdleTimeoutMs" to 45000,
    ).joinToString("") { (key, value) -> "    $key: $value\n" }

    private class Probe(private val lines: List<String>) {
        fun value(name: String) = lines.single { it.startsWith("probe.$name=") }.substringAfter('=')
        val engine get() = value("engine")
        val deployment get() = value("deployment")
        fun key(name: String) = value("key.$name")
        fun provider(name: String) = value("provider.$name")
    }

    private fun probe(
        environment: Map<String, String> = emptyMap(),
        properties: Map<String, String> = emptyMap(),
        keys: List<String> = emptyList(),
    ): Probe {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val classpath = packaged.toString() + File.pathSeparator + System.getProperty("java.class.path")
        val flags = (properties + ("probe.keys" to keys.joinToString(","))).map { (key, value) -> "-D$key=$value" }
        val builder = ProcessBuilder(java, *flags.toTypedArray(), "-cp", classpath, "${PackagedLaunchTest::class.java.packageName}.PackagedLaunchProbeKt")
            .directory(working.toFile())
            .redirectErrorStream(true)
        builder.environment().apply {
            remove("KATALYST_PROFILE")
            remove("KATALYST_CONFIG_DIR")
            putAll(environment)
        }
        val process = builder.start()
        val finished = process.waitFor(90, TimeUnit.SECONDS)
        val output = process.inputStream.bufferedReader().readText()
        check(finished && process.exitValue() == 0) { "probe failed (finished=$finished):\n$output" }
        return Probe(output.lines().filter { it.startsWith("probe.") })
    }

    private fun packaged(name: String, content: String) = Files.writeString(packaged.resolve(name), content)

    // Pins that `port: $PORT` (Ktor's documented form) is expanded for the engine and for the deployment the application sees.
    @Test
    fun `a packaged port that references an environment variable binds the same port in the engine and in deployment`() {
        packaged("application.yaml", "ktor:\n  deployment:\n$required    port: \$KATALYST_TEST_PORT\n")

        val launch = probe(environment = mapOf("KATALYST_TEST_PORT" to "8421"))

        assertEquals("0.0.0.0:8421", launch.engine)
        assertEquals("0.0.0.0:8421", launch.deployment)
    }

    // Pins that `"$VAR:default"` falls back to its default when the variable is unset, and a JVM property is read before the environment as in Ktor.
    @Test
    fun `a packaged reference with a default uses the default and a JVM property beats the environment`() {
        packaged("application.yaml", "ktor:\n  deployment:\n$required    port: \"\$KATALYST_TEST_UNSET_PORT:8123\"\n    host: \"\$KATALYST_TEST_HOST:127.0.0.1\"\n")

        val unset = probe()
        assertEquals("127.0.0.1:8123", unset.engine)
        assertEquals("127.0.0.1:8123", unset.deployment)

        val property = probe(
            environment = mapOf("KATALYST_TEST_UNSET_PORT" to "8300"),
            properties = mapOf("KATALYST_TEST_UNSET_PORT" to "8301"),
        )
        assertEquals("127.0.0.1:8301", property.engine)
        assertEquals("127.0.0.1:8301", property.deployment)
    }

    // Pins the remaining forms of Ktor's syntax: `$$` escape, optional `$?NAME`, and `${NAME}` braces.
    @Test
    fun `packaged references keep Ktor's escape, optional and brace forms`() {
        packaged("application.yaml", """
            ktor:
              deployment:
                port: 8080
                shutdownGracePeriod: 1000
                shutdownTimeout: 5000
                connectionGroupSize: 2
                workerGroupSize: 4
                callGroupSize: 8
                maxInitialLineLength: 4096
                maxHeaderSize: 8192
                maxChunkSize: 8192
                connectionIdleTimeoutMs: 45000
            app:
              escaped: "${'$'}${'$'}KATALYST_TEST_LITERAL"
              optional: "${'$'}?KATALYST_TEST_SURELY_UNSET"
              braced: "${'$'}{KATALYST_TEST_BRACED:fallback}"
              reference: "${'$'}ktor.deployment.port"
        """.trimIndent())

        val launch = probe(keys = listOf("app.escaped", "app.optional", "app.braced", "app.reference"))

        assertEquals("\$KATALYST_TEST_LITERAL", launch.key("app.escaped"))
        assertEquals("<absent>", launch.key("app.optional"))
        assertEquals("fallback", launch.key("app.braced"))
        assertEquals("8080", launch.key("app.reference"))
    }

    // Pins that Ktor's references apply to packaged files only: a value of the external directory that starts with `$` is taken literally, as before.
    @Test
    fun `an external value that starts with a dollar sign stays literal while packaged references still expand`() {
        packaged("application.yaml", "ktor:\n  deployment:\n$required    port: \$KATALYST_TEST_PORT\n")
        Files.writeString(external.resolve("application.yaml"), "app:\n  hash: \"\$2a\$10\$abcdefghijk\"\n")

        val launch = probe(
            environment = mapOf("KATALYST_TEST_PORT" to "8422"),
            properties = mapOf("katalyst.config.dir" to external.toString()),
            keys = listOf("app.hash"),
        )

        assertEquals("0.0.0.0:8422", launch.engine)
        assertEquals("0.0.0.0:8422", launch.deployment)
        assertEquals("\$2a\$10\$abcdefghijk", launch.key("app.hash"))
    }

    // Pins that Ktor read `application.yaml` and `application-<profile>.yaml` from the working directory when the classpath has none.
    @Test
    fun `files in the working directory are used when the classpath has none and never beat the classpath`() {
        Files.writeString(working.resolve("application.yaml"), "ktor:\n  deployment:\n$required    port: 8431\napp:\n  source: working\n")
        Files.writeString(working.resolve("application-prod.yaml"), "app:\n  profile: working-prod\n")

        val plain = probe(keys = listOf("app.source"))
        assertEquals("0.0.0.0:8431", plain.engine)
        assertEquals("0.0.0.0:8431", plain.deployment)
        assertEquals("working", plain.key("app.source"))

        // The application's configuration provider reads the same working-directory files, profile included.
        val profiled = probe(environment = mapOf("KATALYST_PROFILE" to "prod"), keys = listOf("app.source", "app.profile"))
        assertEquals("working", profiled.key("app.source"))
        assertEquals("working-prod", profiled.key("app.profile"))
        assertEquals("working", profiled.provider("app.source"))
        assertEquals("working-prod", profiled.provider("app.profile"))
        assertEquals("0.0.0.0:8431", profiled.deployment)

        packaged("application.yaml", "ktor:\n  deployment:\n$required    port: 8432\napp:\n  source: classpath\n")
        val withClasspath = probe(keys = listOf("app.source"))
        assertEquals("0.0.0.0:8432", withClasspath.engine)
        assertEquals("classpath", withClasspath.key("app.source"))
    }

    // Pins that the working directory is not read once an external directory is configured, which is what the engine did.
    @Test
    fun `the working directory is ignored when an external directory is configured`() {
        Files.writeString(working.resolve("application.yaml"), "ktor:\n  deployment:\n$required    port: 8431\n")
        Files.writeString(external.resolve("application.yaml"), "ktor:\n  deployment:\n$required    port: 8433\n")

        val launch = probe(properties = mapOf("katalyst.config.dir" to external.toString()))

        assertEquals("0.0.0.0:8433", launch.engine)
    }

    // Pins that an empty placeholder is "" for the engine and an absent key for the application, as in beta08.
    @Test
    fun `an empty placeholder is an empty value for the engine and an absent key for the application`() {
        packaged("application.yaml", "ktor:\n  deployment:\n$required    port: 8080\napp:\n  password: \"\${KATALYST_TEST_SURELY_UNSET:}\"\n  token: \"\$KATALYST_TEST_SURELY_UNSET:\"\n")

        val launch = probe(keys = listOf("app.password", "app.token"))

        assertEquals("", launch.key("app.password"))
        assertEquals("", launch.key("app.token"))
        // For the application an empty placeholder means unset: the key is absent.
        assertEquals("<absent>", launch.provider("app.password"))
    }
}
