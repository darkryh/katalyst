package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.aot.configfixtures.*
import io.github.darkryh.katalyst.config.provider.ConfigBinder
import io.github.darkryh.katalyst.config.provider.ConfigBinding
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.di.aot.AotConfigBinders
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The generated binders and `ConfigBinder` are fed the same provider for every fixture: they must read the same keys
 * in the same order and end the same way (the same value, or the same failure with the same causes).
 */
class GeneratedConfigBindingTest {
    @TempDir
    lateinit var output: File

    private val direct = listOf(
        TypedConfig::class.java, OptionalConfig::class.java, ValidatedConfig::class.java, KeyedConfig::class.java,
        Class.forName("io.github.darkryh.katalyst.aot.configfixtures.InternalConfig"), KeyOnlyConfig::class.java,
        ManyOptional::class.java, KebabProbe::class.java, GoodBinding::class.java, ThrowingBinding::class.java, BothBinding::class.java,
        LimitConfig::class.java,
    )

    private val reflective = mapOf(
        UnsupportedConfig::class.java to "unsupported parameter type",
        WrongListConfig::class.java to "unsupported parameter type",
        MissingPrefixConfig::class.java to "neither @ConfigKey nor @ConfigPrefix",
        PrivateConstructorConfig::class.java to "non-public constructor",
        BadShapeBinding::class.java to "ConfigBinding without a single ConfigProvider constructor",
        privateClass() to "non-public class",
    )

    private class Linked(val binders: AotConfigBinders, val indexes: Map<Class<*>, Int>, val fallbacks: Map<Class<*>, String?>)

    private fun <T> linked(block: (Linked) -> T): T {
        val classes = File(javaClass.protectionDomain.codeSource.location.toURI())
        val dependencies = listOf(ConfigBinding::class.java, ConfigProvider::class.java).map {
            File(it.protectionDomain.codeSource.location.toURI())
        }
        ClassFiles(listOf(classes), dependencies, Runtime.version().feature()).use { files ->
            val binders = ConfigBinders(files)
            val emitter = ConfigBinderEmitter(output)
            val indexes = linkedMapOf<Class<*>, Int>()
            val fallbacks = linkedMapOf<Class<*>, String?>()
            for (type in direct + reflective.keys) {
                val (plan, reason) = binders.plan(assertNotNull(files.facts(type.name)))
                if (plan != null) indexes[type] = emitter.add(plan) else fallbacks[type] = reason
            }
            emitter.finish()
            val loader = URLClassLoader(arrayOf(output.toURI().toURL()), javaClass.classLoader)
            loader.use {
                val generated = it.loadClass(PlanFormat.CONFIG_BINDERS).asSubclass(AotConfigBinders::class.java)
                    .getConstructor().newInstance()
                return block(Linked(generated, indexes, fallbacks))
            }
        }
    }

    /** A provider over [values] that records every call, in order. */
    private class RecordingProvider(private val values: Map<String, Any>) : ConfigProvider {
        val calls = mutableListOf<String>()

        @Suppress("UNCHECKED_CAST")
        override fun <T> get(key: String, defaultValue: T?): T? = (values[key] as T?).also { calls += "get $key" } ?: defaultValue
        override fun getString(key: String, default: String): String = (values[key]?.toString() ?: default).also { calls += "getString $key" }
        override fun getInt(key: String, default: Int): Int = ((values[key] as? Number)?.toInt() ?: default).also { calls += "getInt $key" }
        override fun getLong(key: String, default: Long): Long = default.also { calls += "getLong $key" }
        override fun getBoolean(key: String, default: Boolean): Boolean = default.also { calls += "getBoolean $key" }
        override fun getList(key: String, default: List<String>): List<String> = default.also { calls += "getList $key" }
        override fun hasKey(key: String): Boolean = (key in values).also { calls += "hasKey $key" }
        override fun getAllKeys(): Set<String> = values.keys.also { calls += "getAllKeys" }
    }

    private val scenarios: Map<String, Map<String, Any>> = mapOf(
        "empty" to emptyMap(),
        "all valid" to mapOf(
            "typed.name" to "n", "typed.port" to 8080, "typed.big" to "9000000000", "typed.enabled" to "yes",
            "typed.ratio" to "0.25", "typed.factor" to 1.5f, "typed.timeout" to "PT2M", "typed.tags" to "a, b ,c",
            "typed.mode" to "slow",
            "opt.label" to "L", "opt.limit" to "12", "opt.webhook-secret" to "s", "opt.max-http-connections" to 9,
            "opt.retry-delay" to "10s", "opt.ratio" to 2, "opt.enabled" to "off", "opt.mode" to "FAST",
            "opt.tags" to listOf("x", 1), "opt.wait" to "1h",
            "validated.min" to 1, "validated.max" to 5, "absolute.key" to "abs", "ignored.second" to "s2", "other.key" to "77",
            "internal.value" to 1, "k.a" to "ka", "k.b" to "3",
            "m.p00" to 100, "m.p15" to 115, "m.p31" to 131, "m.p32" to 132, "m.p33" to "str",
            "good.value" to "g", "good.count" to 8, "both.value" to "bv",
        ),
        "invalid values" to mapOf(
            "typed.name" to "n", "typed.port" to "eighty", "typed.big" to "1", "typed.enabled" to "maybe", "typed.ratio" to "r",
            "typed.factor" to "f", "typed.timeout" to "soon", "typed.tags" to 5, "typed.mode" to "medium",
            "opt.limit" to "many", "opt.ratio" to "x", "opt.retry-delay" to "never", "opt.mode" to "nope",
            "validated.min" to 9, "validated.max" to 1, "k.b" to "q", "m.p05" to "five",
        ),
        "near misses" to mapOf(
            "typed.name" to "n", "typed.port" to 1, "typed.big" to 1, "typed.enabled" to true, "typed.ratio" to 1.0,
            "typed.factor" to 1.0, "typed.timeout" to "1s", "typed.tags" to "t", "typed.mode" to "FAST",
            "opt.webhookSecret" to "camel", "opt.max_http_connections" to 3, "opt.retryDelay" to "1s",
            "validated.min" to 1, "validated.max" to 1,
        ),
        "required missing one by one" to mapOf("typed.name" to "n", "typed.port" to 1),
    )

    private fun describe(bind: () -> Any): String = try {
        val instance = bind()
        val describes = instance.javaClass.getMethod("toString").declaringClass != Any::class.java
        "bound ${instance.javaClass.name}" + if (describes) " $instance" else ""
    } catch (failure: Throwable) {
        generateSequence(failure) { it.cause }.take(4).joinToString(" <- ") { "${it.javaClass.name}: ${it.message}" }
    }

    private fun reflectively(type: Class<*>, provider: ConfigProvider): Any =
        if (ConfigBinding::class.java.isAssignableFrom(type)) {
            @Suppress("UNCHECKED_CAST")
            ConfigBinder.bindBinding(type.kotlin as KClass<out ConfigBinding>, provider)
        } else {
            ConfigBinder.bind(type.kotlin, provider)
        }

    @Test
    fun `every fixture the linker accepts is bound like ConfigBinder in every scenario`() = linked { linked ->
        assertEquals(direct.toSet(), linked.indexes.keys, "unexpected fallbacks: ${linked.fallbacks}")
        for ((scenario, values) in scenarios) for ((type, index) in linked.indexes) {
            if (type == LimitConfig::class.java) continue // Kotlin reflection cannot use a value class default.
            val expected = RecordingProvider(values)
            val actual = RecordingProvider(values)
            val reference = describe { reflectively(type, expected) }
            val generated = describe { linked.binders.bind(index, actual) }
            assertEquals(reference, generated, "${type.simpleName} / $scenario: outcome")
            if (scenario == "all valid" && type != ThrowingBinding::class.java) {
                assertTrue(generated.startsWith("bound "), "${type.simpleName} should bind with every key present: $generated")
            }
            assertEquals(expected.calls, actual.calls, "${type.simpleName} / $scenario: provider calls")
        }
    }

    @Test
    fun `optional parameters beyond 32 use a second default mask`() = linked { linked ->
        val index = linked.indexes.getValue(ManyOptional::class.java)
        val bound = linked.binders.bind(index, RecordingProvider(mapOf("m.p31" to 1, "m.p33" to "set"))) as ManyOptional
        assertEquals(listOf(0, 15, 1, 32, "set"), listOf(bound.p00, bound.p15, bound.p31, bound.p32, bound.p33))
    }

    @Test
    fun `a value class with a default is bound`() = linked { linked ->
        val index = linked.indexes.getValue(LimitConfig::class.java)
        assertEquals(LimitConfig(5), linked.binders.bind(index, RecordingProvider(emptyMap())))
        assertEquals(LimitConfig(9), linked.binders.bind(index, RecordingProvider(mapOf("limit.max" to "9"))))
        assertEquals("Invalid configuration LimitConfig: max must be positive", assertFailsWith<Exception> {
            linked.binders.bind(index, RecordingProvider(mapOf("limit.max" to 0)))
        }.message)
    }

    @Test
    fun `types the linker cannot bind directly are build errors with the legacy reason`() = linked { linked ->
        for ((type, reason) in reflective) {
            assertTrue(type !in linked.indexes, "${type.simpleName} must not get a generated binder")
            assertTrue(linked.fallbacks.getValue(type)!!.contains(reason), "${type.simpleName}: ${linked.fallbacks[type]}")
        }
    }

    @Test
    fun `requiring a binder for an unsupported type fails the build naming the member and the ConfigBinder message`() {
        val classes = File(javaClass.protectionDomain.codeSource.location.toURI())
        val dependencies = listOf(ConfigBinding::class.java, ConfigProvider::class.java).map {
            File(it.protectionDomain.codeSource.location.toURI())
        }
        ClassFiles(listOf(classes), dependencies, Runtime.version().feature()).use { files ->
            val binders = ConfigBinders(files)
            for (type in listOf(MissingPrefixConfig::class.java, BadShapeBinding::class.java, UnsupportedConfig::class.java)) {
                val build = assertFailsWith<IllegalStateException> { binders.requirePlan(assertNotNull(files.facts(type.name))) }
                val legacy = assertFailsWith<Exception> { reflectively(type, RecordingProvider(mapOf("unsupported.set" to "x"))) }
                val expected = generateSequence<Throwable>(legacy) { it.cause }.first { it !is java.lang.reflect.InvocationTargetException }.message
                assertTrue(build.message!!.startsWith("Cannot link configuration ${type.name}."), build.message)
                assertTrue(expected!!.contains("Unsupported configuration type") || build.message!!.contains(expected.substringBefore(" (")),
                    "build: ${build.message}; legacy: $expected")
            }
        }
    }

    @Test
    fun `a ConfigBinding constructor failure reaches bindAll callers with its message and cause`() {
        val failure = assertFailsWith<Exception> { ConfigBinder.bindBinding(ThrowingBinding::class, RecordingProvider(emptyMap())) }
        assertEquals("boom", failure.message)
        assertEquals(null, failure.cause?.takeIf { it is java.lang.reflect.InvocationTargetException })
    }

    @Test
    fun `the generated plan and ConfigBinder derive the same kebab-case keys`() {
        val samples = listOf("webhookSecret", "maxHTTPConnections", "secretApiKey", "a", "abTest", "x1Y2", "oAuthURL", "aB", "HTTPServer", "")
        for (name in samples) {
            assertEquals(io.github.darkryh.katalyst.config.provider.ConfigKeyNames.kebab(name), ConfigBinders(ClassFiles(emptyList(), emptyList(), 21)).kebab(name), name)
        }
    }

    @Test
    fun `an unsupported constructor failure is reported by ConfigBinder exactly as before`() {
        assertEquals(
            "io.github.darkryh.katalyst.core.config.ConfigException: Config parameter MissingPrefixConfig.orphan needs @ConfigKey or class @ConfigPrefix",
            describe { ConfigBinder.bind(MissingPrefixConfig::class, RecordingProvider(emptyMap())) },
        )
    }
}
