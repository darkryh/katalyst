package io.github.darkryh.katalyst.config.yaml

import io.github.darkryh.katalyst.di.config.KatalystCommandLineConfig
import io.ktor.server.config.ApplicationConfig
import io.ktor.server.engine.EngineSSLConnectorConfig
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import io.github.darkryh.katalyst.core.config.ConfigException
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
