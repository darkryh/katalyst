package io.github.darkryh.katalyst.config.yaml

import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.di.config.KatalystCommandLineConfig
import io.ktor.server.config.ApplicationConfig
import io.ktor.server.engine.EngineSSLConnectorConfig
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import org.junit.jupiter.api.assertAll
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * The engine's configuration is resolved from the same layers as the application's configuration
 * provider, with Ktor's precedence: file configuration (packaged, then the external directory)
 * below JVM `ktor.*` properties below real `-P:` options below `-port` style options.
 */
class YamlLaunchConfigurationTest {
    @TempDir
    lateinit var directory: Path

    private val fixture by lazy { LaunchFixture(directory) }

    private fun engine(vararg arguments: String) = KatalystCommandLineConfig.prepare(arrayOf(*arguments), force = false)

    private fun ApplicationConfig.string(path: String) = property(path).getString()

    private val packagedPort = "ktor:\n  deployment:\n    port: 8080\n"

    private val missing = generateSequence("KATALYST_TEST_LAUNCH_UNSET") { "${it}_" }
        .filter { System.getProperty(it) == null && System.getenv(it) == null }.take(2).toList()
    private val portKey = "ktor.deployment.port"
    private val secretKey = "app.secret"

    private fun requiredForms(test: ((String) -> String) -> Unit) = assertAll(
        "YAML required placeholder and Ktor required reference",
        { test { name -> "\${$name}" } },
        { test { name -> "\$$name" } },
    )

    private fun portPlaceholder(value: String) =
        fixture.packaged("application.yaml", "ktor:\n  deployment:\n    port: \"$value\"\n")

    private fun replacedPort(expected: String, source: String, vararg args: String) = assertAll(
        { assertEquals(expected.toInt(), engine(*args).engineConfig.connectors.single().port) },
        {
            val provider = YamlConfigurationSource()
            assertEquals(expected, provider.getString(portKey))
            assertEquals(source, provider.sourceDiagnostics().provenance[portKey])
        },
    )

    @Test
    fun `an external file satisfies a required packaged port`() = requiredForms { reference ->
        portPlaceholder(reference(missing[0]))
        val external = fixture.external("application.yaml", "ktor:\n  deployment:\n    port: 0\n")
        fixture.launch { replacedPort("0", "file:$external") }
    }

    @Test
    fun `the port command line property satisfies a required packaged port`() = requiredForms { reference ->
        portPlaceholder(reference(missing[0]))
        val args = arrayOf("-P:$portKey=8080", "-P:$portKey=0")
        fixture.launch(args = args) { replacedPort("0", "command-line:-P", *args) }
    }

    @Test
    fun `the ktor system property satisfies a required packaged port without launch args`() = requiredForms { reference ->
        portPlaceholder(reference(missing[0]))
        fixture.launch(properties = mapOf(portKey to "0")) { replacedPort("0", "system-property:$portKey") }
    }

    @Test
    fun `the port option satisfies a required packaged port`() = requiredForms { reference ->
        portPlaceholder(reference(missing[0]))
        val args = arrayOf("-port=8080", "-port=0")
        fixture.launch(args = args) { replacedPort("0", "command-line:-port", *args) }
    }

    @Test
    fun `launch precedence applies to the required port and host`() = requiredForms { reference ->
        val hostKey = "ktor.deployment.host"
        fixture.packaged(
            "application.yaml",
            "ktor:\n  deployment:\n    port: \"${reference(missing[0])}\"\n    host: \"${reference(missing[1])}\"\n",
        )
        val properties = mapOf(portKey to "8080", hostKey to "system-host")
        val options = arrayOf("-P:$portKey=1", "-P:$hostKey=property-host")
        val args = options + arrayOf("-port=0", "-host=first", "-host=127.0.0.1")
        fixture.launch(properties = properties, args = options) { replacedPort("1", "command-line:-P", *options) }
        fixture.launch(properties = properties, args = args) {
            assertAll(
                { replacedPort("0", "command-line:-port", *args) },
                { assertEquals("127.0.0.1", engine(*args).engineConfig.connectors.single().host) },
                {
                    val provider = YamlConfigurationSource()
                    assertEquals("127.0.0.1", provider.getString(hostKey))
                    assertEquals("command-line:-host", provider.sourceDiagnostics().provenance[hostKey])
                },
            )
        }
    }

    @Test
    fun `a command line property satisfies a non ktor key and preserves its exact value`() = requiredForms { reference ->
        fixture.packaged("application.yaml", packagedPort + "app:\n  secret: \"${reference(missing[0])}\"\n")
        assertAll(listOf("", "lead=\${${missing[1]}}=end").map { replacement ->
            {
                val args = arrayOf("-P:$secretKey=$replacement")
                fixture.launch(args = args) {
                    assertAll(
                        { assertEquals(replacement, engine(*args).environment.config.string(secretKey)) },
                        {
                            val provider = YamlConfigurationSource()
                            assertEquals(replacement, provider.getString(secretKey, "absent"))
                            assertEquals("command-line:-P", provider.sourceDiagnostics().provenance[secretKey])
                            assertFalse(secretKey in provider.sourceDiagnostics().unsetKeys)
                        },
                    )
                }
            }
        })
    }

    @Test
    fun `a command line property can replace a list or satisfy its exact index`() = requiredForms { reference ->
        fixture.packaged("application.yaml", packagedPort + "app:\n  tags: ['${reference(missing[0])}', literal]\n")
        val key = "app.tags"
        fun checkList(option: String, expected: List<String>, provenanceKey: String) {
            val args = arrayOf("-P:$option")
            fixture.launch(args = args) {
                assertAll(
                    { assertEquals(expected, engine(*args).environment.config.property(key).getList()) },
                    {
                        val provider = YamlConfigurationSource()
                        assertEquals(expected, provider.getList(key))
                        assertEquals("command-line:-P", provider.sourceDiagnostics().provenance[provenanceKey])
                    },
                )
            }
        }
        assertAll(
            { checkList("$key=one, two, three", listOf("one", "two", "three"), key) },
            { checkList("$key.0=replaced", listOf("replaced", "literal"), "$key.0") },
        )
    }

    @Test
    fun `unreplaced placeholders fail with their original path and no override value`() = requiredForms { reference ->
        fixture.packaged(
            "application.yaml",
            packagedPort + "app:\n  secret: \"${reference(missing[0])}\"\n  tags: ['${reference(missing[1])}']\n",
        )
        val sensitive = "launch-sentinel-2e951"
        val secretArgs = arrayOf("-P:$secretKey=$sensitive")
        fun rejects(expectedKey: String, variable: String, args: Array<String>) = assertAll(
            { checkMissing(assertFailsWith<ConfigException> { engine(*args) }, expectedKey, variable, sensitive) },
            { checkMissing(assertFailsWith<ConfigException> { YamlConfigurationSource() }, expectedKey, variable, sensitive) },
        )
        assertAll(
            { fixture.launch { rejects(secretKey, missing[0], emptyArray()) } },
            {
                fixture.launch(properties = mapOf(secretKey to sensitive), args = arrayOf("-P:app.other=$sensitive")) {
                    rejects(secretKey, missing[0], arrayOf("-P:app.other=$sensitive"))
                }
            },
            { fixture.launch(args = secretArgs) { rejects("app.tags", missing[1], secretArgs) } },
        )
    }

    private fun checkMissing(error: ConfigException, key: String, variable: String, sensitive: String) {
        val expected = "Required environment variable \"$variable\" not found for configuration key '$key' (from application.yaml). " +
            "Set the variable or give the placeholder a default, for example \${$variable:default}."
        assertEquals(expected, (error.cause ?: error).message)
        assertFalse(sensitive in error.stackTraceToString())
    }

    @Test
    fun `set variables and defaults still resolve in the raw provider before server overrides`() = requiredForms { reference ->
        val key = missing[0]
        val args = arrayOf("-port=0")
        portPlaceholder(reference(key))
        fixture.launch(properties = mapOf(key to "8080", portKey to "8081"), args = args) {
            assertEquals("8080", YamlConfigurationSource().getString(portKey))
            assertEquals(0, engine(*args).engineConfig.connectors.single().port)
        }
        portPlaceholder(reference("$key:8080"))
        fixture.launch(properties = mapOf(portKey to "8081"), args = args) {
            assertEquals("8080", YamlConfigurationSource().getString(portKey))
            assertEquals(0, engine(*args).engineConfig.connectors.single().port)
        }
    }

    // Pins finding 5: an unrelated external override used to turn the packaged port into a -P option that beat -Dktor.deployment.port.
    @Test
    fun `an unrelated external override does not change the port chosen by a JVM property`() {
        fixture.packaged("application.yaml", packagedPort)
        fixture.external("application.yaml", "app:\n  name: external\n")

        fixture.launch(properties = mapOf("ktor.deployment.port" to "9000")) {
            val launch = engine()
            assertEquals(9000, launch.engineConfig.connectors.single().port)
            assertEquals("9000", launch.environment.config.string("ktor.deployment.port"))
            assertEquals("external", launch.environment.config.string("app.name"))
        }
    }

    // Pins finding 5: the external layer is file configuration, so it sits above the packaged files and below JVM and command-line values.
    @Test
    fun `precedence runs packaged then external then JVM property then -P then -port`() {
        fixture.packaged("application.yaml", packagedPort)
        fun port(vararg arguments: String, properties: Map<String, String> = emptyMap()) =
            fixture.launch(properties = properties) { engine(*arguments).engineConfig.connectors.single().port }

        assertEquals(8080, port())
        fixture.external("application.yaml", "ktor:\n  deployment:\n    port: 8412\n")
        assertEquals(8412, port())
        assertEquals(9000, port(properties = mapOf("ktor.deployment.port" to "9000")))
        assertEquals(9100, port("-P:ktor.deployment.port=9100", properties = mapOf("ktor.deployment.port" to "9000")))
        assertEquals(9200, port("-port=9200", "-P:ktor.deployment.port=9100", properties = mapOf("ktor.deployment.port" to "9000")))
    }

    // Pins finding 10: a YAML key containing '=' was split by Ktor's argument parser into a different key and value.
    @Test
    fun `external keys and values are preserved exactly instead of passing through argument parsing`() {
        fixture.packaged("application.yaml", packagedPort)
        fixture.external("application.yaml", """
            tokens:
              "token=label": the-value
            app:
              equals: "a=b=c"
              spaces: "  padded value  "
              newline: "line1\nline2"
              empty: ""
        """.trimIndent())

        fixture.launch {
            val config = engine().environment.config
            assertEquals(setOf("token=label"), config.config("tokens").keys())
            assertEquals("the-value", config.string("tokens.token=label"))
            assertEquals("a=b=c", config.string("app.equals"))
            assertEquals("  padded value  ", config.string("app.spaces"))
            assertEquals("line1\nline2", config.string("app.newline"))
            assertEquals("", config.string("app.empty"))
        }
    }

    // Pins finding 10: an external list of objects was concatenated with the packaged list, and `[]` left the packaged objects visible.
    @Test
    fun `an external list replaces the packaged list for configList callers`() {
        fixture.packaged("application.yaml", """
            ktor:
              deployment:
                port: 8080
            app:
              replaced: [{name: packaged-a}, {name: packaged-b}]
              emptied: [{name: packaged-c}]
              untouched: [{name: packaged-d}]
        """.trimIndent())
        fixture.external("application.yaml", "app:\n  replaced: [{name: external}]\n  emptied: []\n")

        fixture.launch {
            val config = engine().environment.config
            assertEquals(listOf("external"), config.configList("app.replaced").map { it.string("name") })
            assertEquals(emptyList(), config.configList("app.emptied"))
            assertEquals(listOf("packaged-d"), config.configList("app.untouched").map { it.string("name") })
        }
    }

    // Pins finding 12: a value that is only valid after the external layer replaces it failed in the engine, which expanded each file before merging.
    @Test
    fun `an unmatched placeholder replaced by a higher layer is accepted by the provider and the engine`() {
        fixture.packaged("application.yaml", "ktor:\n  deployment:\n    port: 8080\napp:\n  secret: \"abc\${unclosed\"\n")
        fixture.external("application.yaml", "app:\n  secret: replaced\n")

        fixture.launch {
            assertEquals("replaced", YamlConfigurationSource().getString("app.secret"))
            assertEquals("replaced", engine().environment.config.string("app.secret"))
        }
    }

    // Pins that a placeholder resolving to an empty string keeps an empty value in the engine configuration, as in beta08 (`${X:}` is a legal way to blank a setting).
    @Test
    fun `a placeholder that resolves to an empty string stays an empty value for the engine`() {
        fixture.packaged("application.yaml", "ktor:\n  deployment:\n    port: 8080\napp:\n  password: \"\${KATALYST_TEST_SURELY_UNSET_VARIABLE:}\"\n  mixed: \"a\${KATALYST_TEST_SURELY_UNSET_VARIABLE:}b\"\n")
        fixture.external("application.yaml", "app:\n  name: external\n  blank: \"\${KATALYST_TEST_SURELY_UNSET_VARIABLE:}\"\n")

        fixture.launch {
            val config = engine().environment.config
            assertEquals("", config.string("app.password"))
            assertEquals("ab", config.string("app.mixed"))
            assertEquals("", config.string("app.blank"))
            // For the application the same placeholder means unset: the key is absent and defaults apply.
            assertEquals(false, YamlConfigurationSource().hasKey("app.password"))
            assertEquals("default", YamlConfigurationSource().getString("app.password", "default"))
        }
    }

    // Pins which names feed `${NAME}`: the JVM property and then the environment variable named exactly NAME, with no case or dot translation.
    @Test
    fun `a JVM property feeds a placeholder only through its exact name`() {
        fixture.packaged(
            "application.yaml",
            "ktor:\n  deployment:\n    port: 8080\napp:\n  secret: \"\${KATALYST_TEST_APP_SECRET:none}\"\n  plain: packaged\n",
        )

        fixture.launch {
            assertEquals("none", YamlConfigurationSource().getString("app.secret"))
        }
        fixture.launch(properties = mapOf("KATALYST_TEST_APP_SECRET" to "from-property")) {
            assertEquals("from-property", YamlConfigurationSource().getString("app.secret"))
            assertEquals("from-property", engine().environment.config.string("app.secret"))
        }
        // Neither the dotted lower-case form nor a property named like the key feeds the placeholder or the key.
        fixture.launch(properties = mapOf("katalyst.test.app.secret" to "x", "app.secret" to "y", "app.plain" to "z")) {
            assertEquals("none", YamlConfigurationSource().getString("app.secret"))
            assertEquals("packaged", YamlConfigurationSource().getString("app.plain"))
            assertEquals("none", engine().environment.config.string("app.secret"))
            assertEquals("packaged", engine().environment.config.string("app.plain"))
        }
    }

    // Pins that a required whole-value `${NAME}` without a default fails the boot, naming the variable, key and file but never a value.
    @Test
    fun `an unset required placeholder fails the engine and the provider without printing any value`() {
        fixture.packaged(
            "application.yaml",
            "ktor:\n  deployment:\n    port: 8080\napp:\n  password: sentinel-secret-91ac\n  url: \"\${KATALYST_TEST_SURELY_UNSET_VARIABLE}\"\n",
        )

        fixture.launch {
            val messages = listOf(
                assertFailsWith<ConfigException> { engine() },
                assertFailsWith<ConfigException> { YamlConfigurationSource() },
            ).map { it.message.orEmpty() + it.cause?.message.orEmpty() }
            for (message in messages) {
                assertContains(message, "KATALYST_TEST_SURELY_UNSET_VARIABLE")
                assertContains(message, "app.url")
                assertContains(message, "application.yaml")
                assertFalse("sentinel-secret-91ac" in message, message)
            }
        }
    }

    // Pins that the requirement ends where a placeholder has a default or a higher layer replaces the value.
    @Test
    fun `a placeholder with a default or replaced by a higher layer does not require the variable`() {
        fixture.packaged(
            "application.yaml",
            "ktor:\n  deployment:\n    port: 8080\napp:\n  required: \"\${KATALYST_TEST_SURELY_UNSET_VARIABLE}\"\n  defaulted: \"\${KATALYST_TEST_SURELY_UNSET_VARIABLE:fallback}\"\n",
        )
        fixture.external("application.yaml", "app:\n  required: replaced\n")

        fixture.launch {
            assertEquals("replaced", engine().environment.config.string("app.required"))
            assertEquals("fallback", engine().environment.config.string("app.defaulted"))
            assertEquals("replaced", YamlConfigurationSource().getString("app.required"))
        }
    }

    // Pins finding 11: Ktor recognizes only `-config=`, but any argument starting with `-config` disabled the external layer.
    @Test
    fun `an option that merely starts with -config does not disable the external layer`() {
        fixture.packaged("application.yaml", packagedPort)
        fixture.external("application.yaml", "ktor:\n  deployment:\n    port: 8412\n")

        fixture.launch {
            assertEquals(8412, engine("-configExtra=ignored").engineConfig.connectors.single().port)
        }
    }

    @Test
    fun `an explicit -config file replaces the Katalyst file layer`() {
        fixture.packaged("application.yaml", packagedPort)
        fixture.external("application.yaml", "ktor:\n  deployment:\n    host: 127.0.0.1\n    port: 8412\n")
        val explicit = fixture.external("explicit.yaml", "ktor:\n  deployment:\n    port: 8414\n")

        fixture.launch {
            val connector = engine("-config=$explicit").engineConfig.connectors.single()
            assertEquals(8414, connector.port)
            assertEquals("0.0.0.0", connector.host)
        }
    }

    @Test
    fun `application modules are never part of the engine environment`() {
        fixture.packaged("application.yaml", "ktor:\n  application:\n    id: demo\n    modules: [com.example.Module]\n  deployment:\n    port: 8080\n")

        fixture.launch {
            val config = engine().environment.config
            assertNull(config.propertyOrNull("ktor.application.modules"))
            assertEquals("demo", config.string("ktor.application.id"))
        }
    }

    @Test
    fun `TLS settings from the layers reach the engine connectors`() {
        val keystore = directory.resolve("keystore.p12")
        val keytool = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "mykey", "-keyalg", "RSA",
            "-dname", "CN=localhost", "-validity", "1", "-keystore", keystore.toString(),
            "-storepass", "changeit", "-keypass", "changeit",
        ).redirectErrorStream(true).start()
        check(keytool.waitFor() == 0) { keytool.inputStream.bufferedReader().readText() }
        fixture.packaged("application.yaml", """
            ktor:
              deployment:
                port: 8080
                sslPort: 8443
              security:
                ssl:
                  keyStore: ${keystore.toString().replace("\\", "/")}
                  keyAlias: mykey
                  keyStorePassword: changeit
                  privateKeyPassword: changeit
                  enabledProtocols: [TLSv1.3]
        """.trimIndent())
        fixture.external("application.yaml", "ktor:\n  deployment:\n    host: 127.0.0.1\n")

        fixture.launch {
            val connectors = engine().engineConfig.connectors
            assertEquals(listOf(8080, 8443), connectors.map { it.port })
            assertEquals(setOf("127.0.0.1"), connectors.map { it.host }.toSet())
            assertEquals(listOf("TLSv1.3"), (connectors.last() as EngineSSLConnectorConfig).enabledProtocols)
        }
    }
}
