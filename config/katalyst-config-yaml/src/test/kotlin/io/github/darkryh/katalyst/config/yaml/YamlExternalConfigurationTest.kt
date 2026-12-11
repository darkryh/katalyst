package io.github.darkryh.katalyst.config.yaml

import io.github.darkryh.katalyst.config.spi.ConfigLoaderResolver
import io.github.darkryh.katalyst.config.yaml.spi.YamlApplicationConfigLoader
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.di.config.KatalystCommandLineConfig
import org.junit.jupiter.api.io.TempDir
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class YamlExternalConfigurationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `external base overrides packaged keys and retains untouched keys`() {
        write("application.yaml", "database:\n  url: jdbc:h2:mem:external\n  username: devéloper")

        assertEquals(
            mapOf("url" to "jdbc:h2:mem:external", "driver" to "org.h2.Driver", "username" to "devéloper", "retries" to 1),
            loader().loadConfiguration()["database"],
        )
    }

    @Test
    fun `external profile works without a packaged profile or external base`() {
        val profileFile = write("application-local.yaml", "database:\n  retries: 27")

        val loaded = loader().loadRawWithOrigins("local")

        assertEquals(27, (loaded.data["database"] as Map<*, *>)["retries"])
        assertEquals(
            listOf("application.yaml" to true, "application-local.yaml" to false,
                "file:${directory.resolve("application.yaml")}" to false, "file:$profileFile" to true),
            loaded.files.toList(),
        )
        assertEquals("file:$profileFile", loaded.origins["database.retries"])
        assertEquals("application.yaml", loaded.origins["database.driver"])
    }

    @Test
    fun `four layers merge deeply in order and record winning origins`() {
        val baseFile = write("application.yaml", "database:\n  url: disk-base\n  retries: 10\n  pool: replaced")
        val profileFile = write("application-four-layers.yaml", "database:\n  retries: 11\n  pool:\n    max: 8")
        val classpath = Files.createDirectory(directory.resolve("classpath"))
        Files.writeString(classpath.resolve("application.yaml"), """
            database:
              retries: 1
              url: packaged-base
              username: packaged-base
              driver: org.h2.Driver
              pool:
                min: 2
        """.trimIndent())
        Files.writeString(classpath.resolve("application-four-layers.yaml"), """
            database:
              retries: 5
              url: packaged-profile
              username: packaged-profile
        """.trimIndent())
        val thread = Thread.currentThread()
        val original = thread.contextClassLoader
        val loaded = URLClassLoader(arrayOf(classpath.toUri().toURL()), null).use { resources ->
            try {
                thread.contextClassLoader = resources
                withExternalProfile("four-layers") {
                    val applicationLoader = YamlApplicationConfigLoader()
                    assertEquals(
                        listOf("application.yaml", "application-four-layers.yaml"),
                        applicationLoader.resolveProfiledPaths(),
                    )
                    assertEquals(
                        mapOf(
                            "database.retries" to "11",
                            "database.url" to "disk-base",
                            "database.username" to "packaged-profile",
                            "database.driver" to "org.h2.Driver",
                            "database.pool.max" to "8",
                        ),
                        applicationLoader.externalOverrides(),
                    )
                }
                loader().loadRawWithOrigins("four-layers")
            } finally {
                thread.contextClassLoader = original
            }
        }

        assertEquals(
            mapOf("retries" to 11, "url" to "disk-base", "username" to "packaged-profile",
                "driver" to "org.h2.Driver", "pool" to mapOf("max" to 8)),
            loaded.data["database"],
        )
        assertEquals(
            mapOf("database" to "file:$profileFile", "database.retries" to "file:$profileFile",
                "database.url" to "file:$baseFile", "database.username" to "application-four-layers.yaml",
                "database.driver" to "application.yaml", "database.pool" to "file:$profileFile",
                "database.pool.max" to "file:$profileFile"),
            loaded.origins,
        )
    }

    @Test
    fun `missing or empty profile in both locations names the profile and directory`() {
        val missing = assertFailsWith<IllegalStateException> { loader().loadConfiguration("local") }
        write("application-local.yaml", "# Empty overlay")
        val empty = assertFailsWith<IllegalStateException> { loader().loadConfiguration("local") }

        for (error in listOf(missing, empty)) {
            assertTrue(error.message.orEmpty().contains("Profile 'local' requested but application-local.yaml not found or empty"))
            assertTrue(error.message.orEmpty().contains(directory.toString()))
        }
    }

    @Test
    fun `missing directory fails with the system property source`() {
        val missing = directory.resolve("missing")
        val loader = loader(property = missing.toString())

        val error = assertFailsWith<IllegalStateException> { loader.loadConfiguration() }
        val sourceError = assertFailsWith<IllegalStateException> { YamlConfigurationSource(loader) }

        assertTrue(error.message.orEmpty().contains(missing.toString()))
        assertTrue(error.message.orEmpty().contains("system-property:katalyst.config.dir"))
        assertEquals(error.message, sourceError.message)
    }

    @Test
    fun `regular file fails with the environment variable source`() {
        val file = write("regular-file", "contents")

        val error = assertFailsWith<IllegalStateException> { loader(property = null, environment = file.toString()).loadConfiguration() }

        assertTrue(error.message.orEmpty().contains(file.toString()))
        assertTrue(error.message.orEmpty().contains("env:KATALYST_CONFIG_DIR"))
    }

    @Test
    fun `system property wins and blank property falls back to the environment`() {
        write("application.yaml", "shared: property")
        val env = Files.createDirectory(directory.resolve("env"))
        Files.writeString(env.resolve("application.yaml"), "shared: environment")

        assertEquals("property", loader(directory.toString(), env.toString()).loadConfiguration()["shared"])
        assertEquals("environment", loader(" \t", env.toString()).loadConfiguration()["shared"])
        assertEquals("property", loader(directory.toString(), " \t").loadConfiguration()["shared"])
    }

    @Test
    fun `blank bootstrap values produce the same diagnostics and data as absent values`() {
        val absent = loader(property = null).loadRawWithOrigins("test")

        assertEquals(absent, loader(" \t", "\t ").loadRawWithOrigins("test"))
        assertEquals(listOf("application.yaml" to true, "application-test.yaml" to true), absent.files.toList())
        assertEquals("application-test.yaml", absent.origins["database.retries"])
        assertEquals("application.yaml", absent.origins["database.driver"])
    }

    @Test
    fun `relative configuration directory resolves against the JVM working directory`() {
        val file = write("application.yaml", "shared: relative")
        val relative = Path.of("").toAbsolutePath().relativize(directory)

        val loaded = loader(property = relative.toString()).loadRawWithOrigins()

        assertEquals("relative", loaded.data["shared"])
        assertEquals("file:$file", loaded.origins["shared"])
    }

    @Test
    fun `raw directory values retain placeholders and the public paths substitute once`() {
        val file = write("application.yaml", """
            database:
              password: ${'$'}{KATALYST_TEST_LITERAL_PLACEHOLDER:}
              fallback: ${'$'}{KATALYST_TEST_LITERAL_PLACEHOLDER_WITH_DEFAULT:local-default}
        """.trimIndent())
        val loader = loader(property = directory.toString())
        val source = YamlConfigurationSource(loader)
        val provider: ConfigProvider = source

        fun database(config: Map<String, Any>) = config["database"] as Map<*, *>

        assertEquals("\${KATALYST_TEST_LITERAL_PLACEHOLDER:}", database(loader.loadRawConfiguration())["password"])
        assertEquals("\${KATALYST_TEST_LITERAL_PLACEHOLDER_WITH_DEFAULT:local-default}", database(loader.loadRawConfiguration())["fallback"])
        assertEquals("abc\${d}ef", database(loader.loadConfiguration())["password"])
        assertEquals("local-default", database(loader.loadConfiguration())["fallback"])
        assertEquals("abc\${d}ef", provider.getString("database.password"))
        assertEquals("local-default", provider.getString("database.fallback"))
        assertEquals("file:$file", source.sourceDiagnostics().provenance["database.password"])
    }

    @Test
    fun `engine command line uses the external profile and preserves explicit overrides`() {
        write("application.yaml", "app:\n  inherited: disk-base")
        val profile = write("application-local.yaml", """
            ktor:
              deployment:
                port: 8412
                watch: [first, second]
                rootPath: /disk
            database:
              url: jdbc:h2:mem:${'$'}{KATALYST_TEST_DB_NAME:external}
            app:
              greeting: disk-profile
        """.trimIndent())
        withExternalProfile("local") {
            val paths = ConfigLoaderResolver.resolveProfiledPaths()
            assertEquals(listOf("application.yaml"), paths)
            val classpath = ConfigLoaderResolver.load(paths)
            assertEquals("8080", classpath.property("ktor.deployment.port").getString())

            val overrides = ConfigLoaderResolver.externalOverrides()
            assertEquals("8412", overrides["ktor.deployment.port"])
            assertEquals("org.h2.Driver", overrides["database.driver"])
            assertEquals("disk-base", overrides["app.inherited"])
            assertEquals("disk-profile", overrides["app.greeting"])
            assertEquals("jdbc:h2:mem:external", overrides["database.url"])
            assertEquals("first", overrides["ktor.deployment.watch.0"])
            assertEquals("second", overrides["ktor.deployment.watch.1"])
            assertEquals("2", overrides["ktor.deployment.watch.size"])

            for (force in listOf(false, true)) {
                val automatic = KatalystCommandLineConfig.prepare(emptyArray(), force)
                assertEquals(8412, automatic.engineConfig.connectors.single().port)
                assertEquals("/disk", automatic.rootConfig.rootPath)
                assertEquals(listOf("first", "second"), automatic.environment.config.property("ktor.deployment.watch").getList())
            }

            val cli = KatalystCommandLineConfig.prepare(arrayOf("-port=8413", "-P:app.greeting=cli=value"), force = false)
            assertEquals(8413, cli.engineConfig.connectors.single().port)
            assertEquals("cli=value", cli.environment.config.property("app.greeting").getString())

            Files.delete(profile)
            val explicit = write("explicit.yaml", "ktor:\n  deployment:\n    port: 8414")
            val explicitConfig = KatalystCommandLineConfig.prepare(arrayOf("-config=$explicit"), force = false)
            assertEquals(8414, explicitConfig.engineConfig.connectors.single().port)

            assertFailsWith<IllegalStateException> { KatalystCommandLineConfig.prepare(emptyArray(), force = false) }
        }
    }

    private fun withExternalProfile(profile: String, block: () -> Unit) {
        val keys = listOf("katalyst.config.dir", "katalyst.profile")
        val previous = keys.associateWith(System::getProperty)
        try {
            System.setProperty("katalyst.config.dir", directory.toString())
            System.setProperty("katalyst.profile", profile)
            block()
        } finally {
            previous.forEach { (key, value) ->
                if (value == null) System.clearProperty(key) else System.setProperty(key, value)
            }
        }
    }

    private fun write(name: String, contents: String): Path = Files.writeString(directory.resolve(name), contents)

    private fun loader(property: String? = directory.toString(), environment: String? = null) = YamlProfileLoader(
        propertyReader = { if (it == "katalyst.config.dir") property else null },
        environmentReader = { if (it == "KATALYST_CONFIG_DIR") environment else null },
    )
}
