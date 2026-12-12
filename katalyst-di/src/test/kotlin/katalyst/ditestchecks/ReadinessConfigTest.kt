package katalyst.ditestchecks

import io.github.darkryh.katalyst.config.provider.ConfigBinder
import io.github.darkryh.katalyst.config.provider.ConfigPrefix
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.di.lifecycle.ReadinessConfig as ActualConfig
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals

/** The direct binding must match what the reflective binder does with an equivalent class. */
class ReadinessConfigTest {
    @ConfigPrefix("readiness")
    data class ReadinessConfig(val checkTimeoutMs: Long = 1_000) {
        init {
            require(checkTimeoutMs > 0) { "readiness.check-timeout-ms must be positive" }
        }
    }

    private fun observe(bind: () -> Long): String = runCatching(bind).fold({ "$it" }) { failure ->
        generateSequence(failure) { it.cause }.joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message}" }
    }

    private fun provider(value: Any?): ConfigProvider =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ConfigProvider::class.java)) { _, method, arguments ->
            when (method.name) {
                "get" -> value ?: arguments[1]
                "hasKey" -> value != null && arguments[0] == "readiness.check-timeout-ms"
                "getAllKeys" -> setOf("readiness.check-timeout-ms")
                else -> error("unexpected ${method.name}")
            }
        } as ConfigProvider

    @Test
    fun `direct binding matches reflective binding`() {
        for (value in listOf(null, 5_000L, 20, "20000", "", "soon", "0", -5L)) {
            val provider = provider(value)
            assertEquals(
                observe { (ConfigBinder.bind(ReadinessConfig::class, provider) as ReadinessConfig).checkTimeoutMs },
                observe { ActualConfig.bind(provider).checkTimeoutMs },
                "value: $value",
            )
        }
    }
}
