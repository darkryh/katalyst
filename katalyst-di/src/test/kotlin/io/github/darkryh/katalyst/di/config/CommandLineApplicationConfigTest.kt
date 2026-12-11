package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.config.provider.ConfigAot
import io.github.darkryh.katalyst.config.provider.ConfigBinder
import io.github.darkryh.katalyst.config.provider.ConfigKey
import io.github.darkryh.katalyst.config.yaml.YamlConfigurationFeature
import io.github.darkryh.katalyst.config.yaml.YamlConfigurationSource
import io.github.darkryh.katalyst.config.yaml.YamlProfileLoader
import io.github.darkryh.katalyst.config.yaml.enableYamlConfiguration
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.core.config.ConfigSourceDiagnostics
import io.github.darkryh.katalyst.di.KatalystApplicationBuilder
import io.github.darkryh.katalyst.di.feature.KatalystBeanContext
import io.github.darkryh.katalyst.core.di.KatalystContainer
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Real `-P:key=value` options reach the application's configuration above the files, as they reach the engine. */
class CommandLineApplicationConfigTest {
    // Keys are named per parameter, not by a prefix annotation, so the DI discovery goldens do not list this class.
    data class Application(
        @ConfigKey("app.greeting") val greeting: String,
        @ConfigKey("app.retries") val retries: Int = 1,
        @ConfigKey("app.name") val name: String = "default",
    )

    private fun source() = YamlConfigurationSource(
        YamlProfileLoader(baseConfigFile = "application-cli-layers.yaml", environmentReader = { null }, propertyReader = { null }),
    )

    /** The provider the container receives for [arguments], taken from the bean module the YAML feature registers. */
    private fun registered(vararg arguments: String): ConfigProvider {
        val builder = KatalystApplicationBuilder(BootstrapArgs.parse(arrayOf(*arguments)))
        builder.features { enableYamlConfiguration(source()) }
        val feature = builder.registeredFeatures().filterIsInstance<YamlConfigurationFeature>().single()
        val definition = feature.provideBeanModules().single().definitions.single { it.type == ConfigProvider::class }
        val container = Proxy.newProxyInstance(
            KatalystContainer::class.java.classLoader, arrayOf(KatalystContainer::class.java),
        ) { _, method, _ -> error("unexpected call to ${method.name}") } as KatalystContainer
        return definition.provider(KatalystBeanContext(container)) as ConfigProvider
    }

    // Pins that `-P:` options never reached the application's ConfigProvider, only the engine.
    @Test
    fun `a command-line option overrides the file value in the provider and keeps equals signs`() {
        val provider = registered("-P:app.greeting=cli=value", "-P:app.extra=only-cli")

        assertEquals("cli=value", provider.getString("app.greeting"))
        assertEquals("only-cli", provider.getString("app.extra"))
        assertEquals("packaged", provider.getString("app.name"))
        assertTrue(provider.hasKey("app.extra"))
        assertTrue("app.extra" in provider.getAllKeys())
    }

    // Pins that typed binding, in the reflective binder and in the calls the generated binders make, sees the option.
    @Test
    fun `typed binding reads the command-line option through the reflective and the generated binder paths`() {
        val provider = registered("-P:app.greeting=cli=value", "-P:app.retries=9")

        val bound = ConfigBinder.bind(Application::class, provider) as Application
        assertEquals(Application("cli=value", 9, "packaged"), bound)

        // What a generated binder does for `retries`: read the raw value, then convert it.
        val raw = ConfigAot.read(provider, "app.retries", "Application", "retries", optional = true, nullable = false)
        assertEquals(9, ConfigAot.int(raw, "app.retries"))
        assertEquals("cli=value", ConfigAot.string(ConfigAot.read(provider, "app.greeting", "Application", "greeting", false, false)))
    }

    // Pins that telemetry's provenance names the command line for the overridden key only.
    @Test
    fun `diagnostics attribute the overridden key to the command line`() {
        val provider = registered("-P:app.greeting=cli")

        val snapshot = (provider as ConfigSourceDiagnostics).sourceDiagnostics()
        assertEquals("command-line:-P", snapshot.provenance["app.greeting"])
        assertEquals("application-cli-layers.yaml", snapshot.provenance["app.name"])
    }

    @Test
    fun `without options the registered provider is the YAML source itself`() {
        assertFalse(registered("-port=8080") is CommandLineLayer)
    }
}
