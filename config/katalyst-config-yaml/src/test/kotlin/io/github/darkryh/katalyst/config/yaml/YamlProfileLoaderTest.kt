package io.github.darkryh.katalyst.config.yaml

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class YamlProfileLoaderTest {

    @Test
    fun `context class loader takes precedence`() {
        val original = Thread.currentThread().contextClassLoader
        val dir = java.nio.file.Files.createTempDirectory("katalyst-profile")
        java.nio.file.Files.writeString(dir.resolve("context.yaml"), "context: loaded")
        val loader = java.net.URLClassLoader(arrayOf(dir.toUri().toURL()), original)
        try {
            Thread.currentThread().contextClassLoader = loader
            assertEquals("loaded", YamlProfileLoader(baseConfigFile = "context.yaml", environmentReader = { null }, propertyReader = { null }).loadConfiguration()["context"])
        } finally {
            Thread.currentThread().contextClassLoader = original
            loader.close()
            java.nio.file.Files.delete(dir.resolve("context.yaml"))
            java.nio.file.Files.delete(dir)
        }
    }

    @Test
    fun `loadConfiguration returns base config when profile unset`() {
        val loader = YamlProfileLoader(
            profileEnvVar = "KTL_PROFILE_TEST",
            baseConfigFile = "application.yaml",
            environmentReader = { null }
        )

        val config = loader.loadConfiguration()

        @Suppress("UNCHECKED_CAST")
        val database = config["database"] as Map<String, Any>
        assertEquals("jdbc:h2:mem:base", database["url"])
        assertEquals(1, database["retries"])
        assertTrue(!config.containsKey("profileOnly"))
    }

    @Test
    fun `loadConfiguration merges profile configuration when present`() {
        val loader = YamlProfileLoader(
            profileEnvVar = "KTL_PROFILE_TEST",
            baseConfigFile = "application.yaml",
            environmentReader = { name -> "test".takeIf { name == "KTL_PROFILE_TEST" } }
        )

        val config = loader.loadConfiguration()
        @Suppress("UNCHECKED_CAST")
        val database = config["database"] as Map<String, Any>
        assertEquals(5, database["retries"])

        @Suppress("UNCHECKED_CAST")
        val feature = config["feature"] as Map<String, Any>
        assertEquals(true, feature["enabled"])
        assertEquals(true, config["profileOnly"])
    }

    @Test
    fun `loadConfiguration fails when requested profile file is missing`() {
        val loader = YamlProfileLoader(
            profileEnvVar = "KTL_PROFILE_TEST",
            baseConfigFile = "application.yaml",
            environmentReader = { name -> "missing-profile".takeIf { name == "KTL_PROFILE_TEST" } }
        )

        kotlin.test.assertFailsWith<IllegalStateException> {
            loader.loadConfiguration()
        }
    }

    @Test
    fun `loadRawConfiguration leaves placeholders verbatim while loadConfiguration resolves them`() {
        // Given - the fixture's password is `${KATALYST_TEST_LITERAL_PLACEHOLDER:}` and the test
        // task exports that variable as the literal text `abc${d}ef`.
        val loader = YamlProfileLoader(
            profileEnvVar = "KTL_PROFILE_TEST",
            baseConfigFile = "application-literal-placeholder.yaml",
            environmentReader = { null },
            propertyReader = { null }
        )

        @Suppress("UNCHECKED_CAST")
        val raw = loader.loadRawConfiguration()["database"] as Map<String, Any>

        @Suppress("UNCHECKED_CAST")
        val substituted = loader.loadConfiguration()["database"] as Map<String, Any>

        // Then - exactly one of the two resolves the placeholder. YamlConfigurationSource uses
        // the raw variant so that it can own the single substitution pass itself.
        assertEquals("\${KATALYST_TEST_LITERAL_PLACEHOLDER:}", raw["password"])
        assertEquals("abc\${d}ef", substituted["password"])
    }

    @Test
    fun `profile overrides base values and falls back when missing`() {
        val loader = YamlProfileLoader(
            profileEnvVar = "KTL_PROFILE_TEST",
            baseConfigFile = "application.yaml",
            environmentReader = { name -> "partial".takeIf { name == "KTL_PROFILE_TEST" } }
        )

        val config = loader.loadConfiguration()
        @Suppress("UNCHECKED_CAST")
        val database = config["database"] as Map<String, Any>
        // port overridden by profile
        assertEquals(9090, database["port"])
        // retries comes from base (missing in profile)
        assertEquals(1, database["retries"])
    }
}
