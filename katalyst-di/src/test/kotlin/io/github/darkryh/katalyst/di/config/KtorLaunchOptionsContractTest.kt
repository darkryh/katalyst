package io.github.darkryh.katalyst.di.config

import io.ktor.server.application.ServerConfig
import io.ktor.server.config.ApplicationConfigurationException
import io.ktor.server.engine.CommandLineConfig
import io.ktor.server.engine.ConfigKeys
import io.ktor.server.engine.ConnectorType
import io.ktor.server.engine.EngineSSLConnectorConfig
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class KtorLaunchOptionsContractTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `launch values match Ktor option mappings and precedence`() {
        val firstStore = createKeystore()
        val lastStore = Files.copy(firstStore, directory.resolve("second=fixture.p12"))
        val watchPaths = ServerConfig::class.java.getDeclaredField("watchPaths").apply { isAccessible = true }
        val cases = mapOf(
            "-port" to Case("1", "0", 0) { it.engineConfig.connectors.single { c -> c.type == ConnectorType.HTTP }.port },
            "-host" to Case("first.example", "127.0.0.1") { it.engineConfig.connectors.map { c -> c.host }.toSet().single() },
            "-sslPort" to Case("1", "0", 0) { it.sslConnector().port },
            "-sslKeyStore" to Case(firstStore.toString(), lastStore.toString(), lastStore.toFile()) { it.sslConnector().keyStorePath },
            "-path" to Case("/before", "/after=path") { it.rootConfig.rootPath },
            "-watch" to Case("before.jar,unused", "after.jar,classes", listOf("after.jar", "classes")) {
                watchPaths.get(it.rootConfig)
            },
        )
        val base = arrayOf(
            "-config=",
            "-P:${ConfigKeys.hostPortPath}=8080",
            "-P:${ConfigKeys.hostSslPortPath}=8443",
            "-P:${ConfigKeys.hostSslKeyStore}=$firstStore",
            "-P:${ConfigKeys.hostSslKeyStorePassword}=changeit",
            "-P:${ConfigKeys.hostSslPrivateKeyPassword}=changeit",
            "-P:${ConfigKeys.hostSslKeyAlias}=mykey",
        )
        fun ktor(vararg args: String) = CommandLineConfig(base + args)

        val mappings = KatalystCommandLineConfig.engineOptions
        assertEquals(cases.keys, mappings.keys, "Every shared option mapping needs a Ktor contract case")
        for ((option, key) in mappings) {
            val case = cases.getValue(option)
            val firstOption = "$option=${case.first}"
            val lastOption = "$option=${case.last}"
            fun properties(value: String): Array<String> =
                if (option == "-watch") {
                    // Ktor's -P list form uses indexed keys. The native option accepts comma-separated values.
                    value.split(',').mapIndexed { index, item -> "-P:$key.$index=$item" }.toTypedArray()
                } else arrayOf("-P:$key=$value")

            if (option == "-watch") {
                assertFailsWith<ApplicationConfigurationException> { ktor("-P:$key=${case.last}") }
            }

            val fromOption = case.read(ktor(lastOption))
            assertEquals(case.expected, fromOption, "$option")
            assertEquals(fromOption, case.read(ktor(*properties(case.last))), "$option maps to $key")
            assertEquals(fromOption, case.read(ktor(firstOption, lastOption)), "$option uses the last duplicate")
            assertEquals(
                fromOption,
                case.read(ktor(*properties(case.first), *properties(case.last))),
                "$key uses the last -P duplicate",
            )
            assertEquals(fromOption, case.read(ktor(lastOption, *properties(case.first))), "$option overrides -P:$key")

            for (args in listOf(arrayOf(lastOption), arrayOf(firstOption, lastOption, "-P:$key=${case.first}"))) {
                val launchValue = assertNotNull(KatalystCommandLineConfig.launchValues(args)[key], "$option maps to $key")
                assertEquals(case.last, launchValue.value, "$option uses the winning value")
                assertEquals("command-line:$option", launchValue.source)
            }
        }
    }

    private fun CommandLineConfig.sslConnector(): EngineSSLConnectorConfig =
        engineConfig.connectors.filterIsInstance<EngineSSLConnectorConfig>().single()

    private fun createKeystore(): Path {
        val keystore = directory.resolve("fixture.p12")
        val output = directory.resolve("keytool.log")
        val keytool = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "mykey", "-keyalg", "RSA",
            "-dname", "CN=localhost", "-validity", "1", "-keystore", keystore.toString(),
            "-storepass", "changeit", "-keypass", "changeit",
        ).redirectErrorStream(true).redirectOutput(output.toFile()).start()
        try {
            assertTrue(keytool.waitFor(30, SECONDS), "keytool timed out")
            assertEquals(0, keytool.exitValue(), Files.readString(output))
        } finally {
            if (keytool.isAlive) keytool.destroyForcibly()
        }
        return keystore
    }

    private class Case(
        val first: String,
        val last: String,
        val expected: Any = last,
        val read: (CommandLineConfig) -> Any?,
    )
}
