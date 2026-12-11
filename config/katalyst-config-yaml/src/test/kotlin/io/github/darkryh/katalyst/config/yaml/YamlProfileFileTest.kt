package io.github.darkryh.katalyst.config.yaml

import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.di.config.KatalystCommandLineConfig
import org.junit.jupiter.api.io.TempDir
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class YamlProfileFileTest {
    @TempDir
    lateinit var directory: Path

    private val classpath get() = directory.resolve("classpath")
    private val external get() = directory.resolve("external")
    private val emptyDocuments = listOf("", " \t\r\n\n", " \t# comment\n# another comment\n", "\uFEFF", "{}\n")
    private val baseFile = "application.yaml"
    private val profileFile = "application-file-test.yaml"
    private val settings = "ktor:\n  deployment:\n    port: 8415\n"

    // Pins C1: an empty classpath application.yaml crashed boot with EmptyYamlDocumentException while the external copy was accepted.
    @Test
    fun `empty base files in both locations contribute no settings or origins`() = withConfiguration(profile = null) {
        for (empty in emptyDocuments) {
            Files.writeString(classpath.resolve(baseFile), empty)
            Files.writeString(external.resolve(baseFile), empty)

            val source = YamlConfigurationSource()
            assertEquals(emptySet(), source.getAllKeys())
            assertEquals(emptyMap(), source.sourceDiagnostics().provenance)
            assertEquals(mapOf(baseFile to true, "file:${external.resolve(baseFile)}" to true), source.sourceDiagnostics().filesLoaded)
            assertEquals(8415, engineConfig("-port=8415").engineConfig.connectors.single().port)
        }
    }

    // Pins C1: Ktor re-read an empty packaged file and failed on it.
    @Test
    fun `empty packaged base does not trigger Ktor default YAML loading`() = withConfiguration(profile = null, useExternal = false) {
        Files.writeString(classpath.resolve(baseFile), "# No packaged defaults\n")

        assertEquals(emptyMap(), YamlProfileLoader().loadConfiguration())
        assertEquals(8415, engineConfig("-port=8415").engineConfig.connectors.single().port)
    }

    // Pins C1: an empty classpath profile file crashed boot even when the external profile held the settings.
    @Test
    fun `empty packaged profile leaves the external profile active`() = withConfiguration {
        Files.writeString(classpath.resolve(baseFile), "base: packaged")
        val profile = Files.writeString(external.resolve(profileFile), settings)
        for (empty in emptyDocuments) {
            Files.writeString(classpath.resolve(profileFile), empty)

            val source = YamlConfigurationSource()
            assertEquals("packaged", source.getString("base"))
            assertEquals("file:$profile", source.sourceDiagnostics().provenance["ktor.deployment.port"])
            assertEquals(8415, engineConfig().engineConfig.connectors.single().port)
        }
    }

    // Pins C1: whitespace-only content with a tab was rejected as malformed instead of contributing nothing.
    @Test
    fun `empty external profile leaves the packaged profile active`() = withConfiguration {
        Files.writeString(classpath.resolve(baseFile), "base: packaged")
        Files.writeString(classpath.resolve(profileFile), settings)
        for (empty in emptyDocuments) {
            Files.writeString(external.resolve(profileFile), empty)

            val source = YamlConfigurationSource()
            assertEquals(profileFile, source.sourceDiagnostics().provenance["ktor.deployment.port"])
            assertEquals(8415, engineConfig().engineConfig.connectors.single().port)
        }
    }

    // Pins C1: every empty-profile combination must report the same "Profile requested but ... not found or empty" error.
    @Test
    fun `empty profiles report the requested profile with either file alone or both files present`() = withConfiguration {
        Files.writeString(classpath.resolve(baseFile), settings)
        val packaged = classpath.resolve(profileFile)
        val onDisk = external.resolve(profileFile)
        for ((packagedEmpty, externalEmpty) in listOf(true to false, false to true, true to true)) {
            Files.deleteIfExists(packaged)
            Files.deleteIfExists(onDisk)
            if (packagedEmpty) Files.writeString(packaged, "# Empty packaged profile")
            if (externalEmpty) Files.writeString(onDisk, "\uFEFF \n")

            val expected = "Profile 'file-test' requested but $profileFile not found or empty"
            val loaderError = assertFailsWith<IllegalStateException> { YamlProfileLoader().loadConfiguration() }
            val engineError = assertFailsWith<IllegalStateException> { engineConfig() }
            for (error in listOf(loaderError, engineError)) {
                assertContains(assertNotNull(error.message), expected)
                assertContains(assertNotNull(error.message), external.toString())
            }
        }
    }

    // Pins C1: the profile error was a raw Ktor exception when the only profile file was empty.
    @Test
    fun `empty packaged profile without an external directory reports the profile error`() =
        withConfiguration(useExternal = false) {
            Files.writeString(classpath.resolve(baseFile), settings)
            Files.writeString(classpath.resolve(profileFile), "# Empty packaged profile")

            val error = assertFailsWith<IllegalStateException> { engineConfig() }
            assertContains(assertNotNull(error.message), "Profile 'file-test' requested but $profileFile not found or empty")
        }

    // Pins C1 audit: BOM, interpolation and origins must behave the same in both locations.
    @Test
    fun `both locations accept UTF-8 BOM and preserve interpolation and origins`() = withConfiguration {
        Files.writeString(classpath.resolve(baseFile), settings)
        Files.writeString(classpath.resolve(profileFile), "\uFEFFpackaged: café-\${KATALYST_TEST_LITERAL_PLACEHOLDER}")
        val profile = Files.writeString(external.resolve(profileFile), "\uFEFFexternal: piñata-\${KATALYST_TEST_LITERAL_PLACEHOLDER}")

        val source = YamlConfigurationSource()
        assertEquals("café-abc\${d}ef", source.getString("packaged"))
        assertEquals("piñata-abc\${d}ef", source.getString("external"))
        assertEquals(profileFile, source.sourceDiagnostics().provenance["packaged"])
        assertEquals("file:$profile", source.sourceDiagnostics().provenance["external"])
        val engine = engineConfig()
        assertEquals(source.getString("packaged"), engine.environment.config.property("packaged").getString())
        assertEquals(source.getString("external"), engine.environment.config.property("external").getString())
    }

    // Pins C1: a malformed file must fail with a message naming it, whichever layer supplies the settings.
    @Test
    fun `malformed base and profile files name their source even when another layer provides settings`() = withConfiguration {
        for (filename in listOf(baseFile, profileFile)) {
            val otherFilename = if (filename == baseFile) profileFile else baseFile
            Files.writeString(classpath.resolve(otherFilename), settings)
            for ((folder, origin) in listOf(classpath to "classpath:$filename", external to "file:${external.resolve(filename)}")) {
                val malformed = Files.writeString(folder.resolve(filename), "invalid: [unclosed\n")
                val sourceError = assertFailsWith<ConfigException> { YamlConfigurationSource() }
                val engineError = assertFailsWith<ConfigException> { engineConfig() }
                for (error in listOf(sourceError, engineError)) {
                    assertContains(assertNotNull(error.message), origin)
                    assertContains(assertNotNull(error.message), "expected ',' or ']'")
                    assertNull(error.cause?.cause, "the raw parser exception must not be retained")
                }
                Files.delete(malformed)
            }
        }
    }

    // Pins C1 audit: invalid UTF-8 was silently replaced for classpath resources.
    @Test
    fun `invalid UTF-8 is reported in both locations`() = withConfiguration(profile = null) {
        val invalid = "value: ".toByteArray() + byteArrayOf(0xC3.toByte())
        for ((folder, origin) in listOf(classpath to "classpath:$baseFile", external to "file:${external.resolve(baseFile)}")) {
            val file = Files.write(folder.resolve(baseFile), invalid)
            val error = assertFailsWith<ConfigException> { YamlProfileLoader().loadConfiguration() }
            assertContains(assertNotNull(error.message), origin)
            assertContains(assertNotNull(error.message), "UTF-8")
            Files.delete(file)
        }
    }

    private fun engineConfig(vararg arguments: String) = KatalystCommandLineConfig.prepare(arrayOf(*arguments), force = false)

    private fun withConfiguration(profile: String? = "file-test", useExternal: Boolean = true, block: () -> Unit) {
        Files.createDirectory(classpath)
        Files.createDirectory(external)
        val thread = Thread.currentThread()
        val previousLoader = thread.contextClassLoader
        val properties = mapOf("katalyst.profile" to profile, "katalyst.config.dir" to external.toString().takeIf { useExternal })
        val previousProperties = properties.keys.associateWith(System::getProperty)
        fun setProperties(values: Map<String, String?>) = values.forEach { (key, value) ->
            if (value == null) System.clearProperty(key) else System.setProperty(key, value)
        }
        val loader = object : URLClassLoader(arrayOf(classpath.toUri().toURL()), previousLoader) {
            override fun getResource(name: String) = findResource(name) ?: super.getResource(name)
        }
        loader.use { resources ->
            try {
                thread.contextClassLoader = resources
                setProperties(properties)
                block()
            } finally {
                setProperties(previousProperties)
                thread.contextClassLoader = previousLoader
            }
        }
    }
}
