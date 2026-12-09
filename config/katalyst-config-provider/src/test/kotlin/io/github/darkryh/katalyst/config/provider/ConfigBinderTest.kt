package io.github.darkryh.katalyst.config.provider

import io.github.darkryh.katalyst.config.provider.binderfixtures.AlphaConfig
import io.github.darkryh.katalyst.config.provider.binderfixtures.BetaBinding
import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.golden.assertDiscoveryGolden
import kotlin.reflect.full.primaryConstructor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for [ConfigBinder] — the reflective annotation-driven config binder (change A).
 *
 * Covers: kebab-case key derivation from [ConfigPrefix], Kotlin defaults for absent keys,
 * fail-fast on missing required keys (naming the key), [ConfigKey] absolute overrides,
 * nullable-property null when absent, fail-fast on present-but-malformed values,
 * data-class `init { require(...) }` validation and the [ConfigBinding] escape hatch.
 */
class ConfigBinderTest {

    private class FakeConfigProvider(private val data: Map<String, Any?> = emptyMap()) : ConfigProvider {
        @Suppress("UNCHECKED_CAST")
        override fun <T> get(key: String, defaultValue: T?): T? = data[key] as? T ?: defaultValue
        override fun getString(key: String, default: String): String = data[key]?.toString() ?: default
        override fun getInt(key: String, default: Int): Int = (data[key] as? Number)?.toInt() ?: default
        override fun getLong(key: String, default: Long): Long = (data[key] as? Number)?.toLong() ?: default
        override fun getBoolean(key: String, default: Boolean): Boolean = (data[key] as? Boolean) ?: default
        override fun getList(key: String, default: List<String>): List<String> = default
        override fun hasKey(key: String): Boolean = data.containsKey(key)
        override fun getAllKeys(): Set<String> = data.keys
    }

    @ConfigPrefix("mail")
    data class MailConfig(
        val webhookSecret: String = "",
        val replaySecret: String = "",
        val maxRetries: Int = 3,
    )

    @ConfigPrefix("db")
    data class DbConfig(
        val url: String,
        @ConfigKey("custom.timeout.ms") val timeoutMs: Long = 1000,
        val poolSize: Int?,
    )

    @ConfigPrefix("v")
    data class ValidatedConfig(val port: Int = 0) {
        init { require(port in 1..65535) { "port must be in 1..65535, was $port" } }
    }

    class DecodedBinding(provider: ConfigProvider) : ConfigBinding {
        val token: String = provider.requiredString("secret.token")
    }

    enum class Mode { FAST, SLOW }
    @ConfigPrefix("extended")
    data class ExtendedConfig(
        val jwtURL: String, val maxHTTPConnections: Int, val userId: String,
        val ratio: Double, val fraction: Float, val mode: Mode, val timeout: Duration,
        val labels: List<String>, val optional: String?, val fallback: Int = 7,
    )

    @Test
    fun `manual binding retains the frozen reads, values and failures`() {
        val sibling = "io.github.darkryh.katalyst.config.provider"
        // The frozen fixtures, in the order the former runtime discovery listed them.
        val roots = linkedMapOf(
            "$sibling.charfixtures" to listOf(
                "$sibling.charfixtures.AnnotatedBinding",
                "$sibling.charfixtures.ConfigHolder\$NestedPrefixed",
                "$sibling.charfixtures.ConcretePrefixed",
                "$sibling.charfixtures.ConcreteBinding",
                "$sibling.charfixtures.ConfigFactory\$anonymous\$1",
            ),
            "$sibling.binderfixtures" to listOf("$sibling.binderfixtures.AlphaConfig", "$sibling.binderfixtures.BetaBinding"),
        )
        val snapshot = buildString {
            for ((root, names) in roots) {
                appendLine("root $root")
                for (type in names.map { Class.forName(it).kotlin }) {
                    appendLine("  ${type.java.name} ctor=${type.primaryConstructor?.parameters?.joinToString { it.type.toString() }}")
                    appendBindingOutcome {
                        if (ConfigBinding::class.java.isAssignableFrom(type.java)) {
                            ConfigBinder.bindBinding(type.java.asSubclass(ConfigBinding::class.java).kotlin, FakeConfigProvider())
                        } else {
                            ConfigBinder.bind(type, FakeConfigProvider())
                        }
                    }
                }
            }
            val scenarios = mapOf(
                "defaults" to emptyMap(),
                "valid" to mapOf("db.url" to "test-db", "custom.timeout.ms" to 42L, "db.pool-size" to 4),
                "malformed" to mapOf("db.url" to "test-db", "db.pool-size" to "invalid"),
            )
            for ((label, values) in scenarios) {
                val calls = mutableListOf<String>()
                val underlying = FakeConfigProvider(values)
                val provider = object : ConfigProvider by underlying {
                    override fun hasKey(key: String): Boolean =
                        underlying.hasKey(key).also { calls += "hasKey $key -> $it" }

                    override fun <T> get(key: String, defaultValue: T?): T? =
                        underlying.get(key, defaultValue).also { calls += "get $key -> $it" }

                    override fun getAllKeys(): Set<String> =
                        underlying.getAllKeys().also { calls += "getAllKeys" }
                }
                appendLine("bind DbConfig $label")
                appendBindingOutcome { ConfigBinder.bind(DbConfig::class, provider) }
                calls.forEach { appendLine("    $it") }
            }
            appendLine("bind ValidatedConfig invalid constructor value")
            appendBindingOutcome { ConfigBinder.bind(ValidatedConfig::class, FakeConfigProvider(mapOf("v.port" to 70000))) }
        }
        assertDiscoveryGolden("runtime-config-binding", snapshot)
    }

    private fun StringBuilder.appendBindingOutcome(bind: () -> Any) {
        try {
            val bound = bind()
            val description = when (bound) {
                is AlphaConfig, is DbConfig, is ValidatedConfig -> bound.toString()
                is BetaBinding -> "flag=${bound.flag}"
                else -> bound.javaClass.name
            }
            appendLine("    bound $description")
        } catch (failure: Exception) {
            generateSequence<Throwable>(failure) { it.cause }.forEach {
                appendLine("    ${it.javaClass.name}: ${it.message}")
            }
        }
    }

    @Test
    fun `binds extended types and acronym keys`() {
        val values = mapOf(
            "extended.jwt-url" to "url", "extended.max-http-connections" to 4,
            "extended.user-id" to "id", "extended.ratio" to "1.5", "extended.fraction" to "0.5",
            "extended.mode" to "fast", "extended.timeout" to "30s", "extended.labels" to "a, b",
        )
        val config = ConfigBinder.bind(ExtendedConfig::class, FakeConfigProvider(values)) as ExtendedConfig
        assertEquals(ExtendedConfig("url", 4, "id", 1.5, 0.5f, Mode.FAST, 30.seconds, listOf("a", "b"), null), config)
        val alternative = values + mapOf("extended.timeout" to "PT30S", "extended.labels" to listOf("a", "b"))
        assertEquals(config, ConfigBinder.bind(ExtendedConfig::class, FakeConfigProvider(alternative)))
    }

    @Test
    fun `binds prefixed properties to kebab-case keys`() {
        val provider = FakeConfigProvider(
            mapOf(
                "mail.webhook-secret" to "ws",
                "mail.replay-secret" to "rs",
                "mail.max-retries" to 5,
            )
        )
        val config = ConfigBinder.bind(MailConfig::class, provider) as MailConfig
        assertEquals(MailConfig("ws", "rs", 5), config)
    }

    @Test
    fun `uses kotlin defaults when keys are absent`() {
        val config = ConfigBinder.bind(MailConfig::class, FakeConfigProvider()) as MailConfig
        assertEquals(MailConfig(webhookSecret = "", replaySecret = "", maxRetries = 3), config)
    }

    @Test
    fun `throws ConfigException naming the key when a required key is missing`() {
        val ex = assertFailsWith<ConfigException> {
            ConfigBinder.bind(DbConfig::class, FakeConfigProvider(mapOf("custom.timeout.ms" to 42L)))
        }
        assertTrue(ex.message.orEmpty().contains("db.url"), "message should name the missing key: ${ex.message}")
    }

    @Test
    fun `ConfigKey overrides the class prefix`() {
        val provider = FakeConfigProvider(mapOf("db.url" to "jdbc://x", "custom.timeout.ms" to 42L))
        val config = ConfigBinder.bind(DbConfig::class, provider) as DbConfig
        assertEquals("jdbc://x", config.url)
        assertEquals(42L, config.timeoutMs) // proves custom.timeout.ms was used, not db.timeout-ms
    }

    @Test
    fun `nullable property without default is null when key absent`() {
        val config = ConfigBinder.bind(DbConfig::class, FakeConfigProvider(mapOf("db.url" to "u"))) as DbConfig
        assertNull(config.poolSize)
    }

    @Test
    fun `throws ConfigException when a present value is malformed`() {
        val provider = FakeConfigProvider(mapOf("mail.max-retries" to "not-a-number"))
        assertFailsWith<ConfigException> { ConfigBinder.bind(MailConfig::class, provider) }
    }

    @Test
    fun `throws ConfigException naming the key when a present String key resolves to null`() {
        // hasKey() reports "db.url" as present (the map contains the key), but get() resolves
        // to null. Int/Long/Boolean already fail fast on this via requireRaw(); the String path
        // must now do the same instead of silently binding null into a non-nullable parameter.
        val data: Map<String, Any?> = mapOf("db.url" to null, "custom.timeout.ms" to 42L)
        val ex = assertFailsWith<ConfigException> {
            ConfigBinder.bind(DbConfig::class, FakeConfigProvider(data))
        }
        assertTrue(ex.message.orEmpty().contains("db.url"), "message should name the key: ${ex.message}")
    }

    @Test
    fun `still accepts a legitimately blank required String value`() {
        // The null-guard added for the case above must not reject genuine empty/blank strings -
        // only an actual null raw value is a failure.
        val provider = FakeConfigProvider(mapOf("mail.webhook-secret" to "", "mail.replay-secret" to ""))
        val config = ConfigBinder.bind(MailConfig::class, provider) as MailConfig
        assertEquals("", config.webhookSecret)
    }

    @Test
    fun `runs data class init validation and surfaces failure as ConfigException`() {
        val provider = FakeConfigProvider(mapOf("v.port" to 70000))
        val ex = assertFailsWith<ConfigException> { ConfigBinder.bind(ValidatedConfig::class, provider) }
        assertTrue(ex.message.orEmpty().contains("ValidatedConfig"), "should name the type: ${ex.message}")
    }

    @Test
    fun `accepts values that pass init validation`() {
        val config = ConfigBinder.bind(ValidatedConfig::class, FakeConfigProvider(mapOf("v.port" to 8080))) as ValidatedConfig
        assertEquals(8080, config.port)
    }

    @Test
    fun `bindBinding instantiates a ConfigBinding with the provider`() {
        val binding = ConfigBinder.bindBinding(DecodedBinding::class, FakeConfigProvider(mapOf("secret.token" to "abc")))
        assertEquals("abc", (binding as DecodedBinding).token)
    }

    @Test
    fun `bind binds a class that lives outside any scanned package`() {
        val provider = FakeConfigProvider(mapOf("mail.webhook-secret" to "ws", "mail.replay-secret" to "rs"))
        val mail = ConfigBinder.bind(MailConfig::class, provider) as? MailConfig
        assertEquals(MailConfig(webhookSecret = "ws", replaySecret = "rs", maxRetries = 3), mail)
    }
}
