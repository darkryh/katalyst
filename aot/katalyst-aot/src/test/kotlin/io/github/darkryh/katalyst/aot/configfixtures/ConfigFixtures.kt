package io.github.darkryh.katalyst.aot.configfixtures

import io.github.darkryh.katalyst.config.provider.ConfigBinding
import io.github.darkryh.katalyst.config.provider.ConfigKey
import io.github.darkryh.katalyst.config.provider.ConfigPrefix
import io.github.darkryh.katalyst.core.config.ConfigProvider
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

enum class Mode { FAST, SLOW }

@ConfigPrefix("typed")
data class TypedConfig(
    val name: String,
    val port: Int,
    val big: Long,
    val enabled: Boolean,
    val ratio: Double,
    val factor: Float,
    val timeout: Duration,
    val tags: List<String>,
    val mode: Mode,
)

@ConfigPrefix("opt")
data class OptionalConfig(
    val label: String?,
    val limit: Int?,
    val webhookSecret: String = "none",
    val maxHTTPConnections: Int = 4,
    val retryDelay: Duration = 5.seconds,
    val ratio: Double = 0.5,
    val enabled: Boolean = true,
    val mode: Mode = Mode.SLOW,
    val tags: List<String> = listOf("a"),
    val wait: Duration? = null,
)

@ConfigPrefix("validated")
class ValidatedConfig(val min: Int, val max: Int) {
    init {
        require(min <= max) { "min must not exceed max" }
    }
}

@ConfigPrefix("ignored")
class KeyedConfig(@ConfigKey("absolute.key") val first: String, val second: String = "d", @ConfigKey("other.key") val third: Long = 3L)

@ConfigPrefix("internal")
internal class InternalConfig(val value: Int = 7)

/** No prefix, but every parameter names its key: bindable. */
class KeyOnlyConfig(@ConfigKey("k.a") val a: String, @ConfigKey("k.b") val b: Int?)

class ManyOptional(
    @ConfigKey("m.p00") val p00: Int = 0, @ConfigKey("m.p01") val p01: Int = 1, @ConfigKey("m.p02") val p02: Int = 2,
    @ConfigKey("m.p03") val p03: Int = 3, @ConfigKey("m.p04") val p04: Int = 4, @ConfigKey("m.p05") val p05: Int = 5,
    @ConfigKey("m.p06") val p06: Int = 6, @ConfigKey("m.p07") val p07: Int = 7, @ConfigKey("m.p08") val p08: Int = 8,
    @ConfigKey("m.p09") val p09: Int = 9, @ConfigKey("m.p10") val p10: Int = 10, @ConfigKey("m.p11") val p11: Int = 11,
    @ConfigKey("m.p12") val p12: Int = 12, @ConfigKey("m.p13") val p13: Int = 13, @ConfigKey("m.p14") val p14: Int = 14,
    @ConfigKey("m.p15") val p15: Int = 15, @ConfigKey("m.p16") val p16: Int = 16, @ConfigKey("m.p17") val p17: Int = 17,
    @ConfigKey("m.p18") val p18: Int = 18, @ConfigKey("m.p19") val p19: Int = 19, @ConfigKey("m.p20") val p20: Int = 20,
    @ConfigKey("m.p21") val p21: Int = 21, @ConfigKey("m.p22") val p22: Int = 22, @ConfigKey("m.p23") val p23: Int = 23,
    @ConfigKey("m.p24") val p24: Int = 24, @ConfigKey("m.p25") val p25: Int = 25, @ConfigKey("m.p26") val p26: Int = 26,
    @ConfigKey("m.p27") val p27: Int = 27, @ConfigKey("m.p28") val p28: Int = 28, @ConfigKey("m.p29") val p29: Int = 29,
    @ConfigKey("m.p30") val p30: Int = 30, @ConfigKey("m.p31") val p31: Int = 31, @ConfigKey("m.p32") val p32: Int = 32,
    @ConfigKey("m.p33") val p33: String = "x",
) {
    override fun toString(): String = listOf(p00, p15, p31, p32, p33).toString()
}

/** Every parameter is optional so ConfigBinder only probes the derived keys: camelCase, acronyms and digits. */
@ConfigPrefix("p")
class KebabProbe(
    val webhookSecret: String = "", val maxHTTPConnections: Int = 1, val secretApiKey: String = "", val a: String = "",
    val abTest: String = "", val x1Y2: String = "", val oAuthURL: String = "", val aB: String = "", val HTTPServer: String = "",
)

@JvmInline
@ConfigPrefix("limit")
value class LimitConfig(val max: Int = 5) {
    init {
        require(max > 0) { "max must be positive" }
    }
}

class GoodBinding(provider: ConfigProvider) : ConfigBinding {
    val value: String = provider.getString("good.value", "fallback")
    val count: Int = provider.getInt("good.count", 3)
}

class ThrowingBinding(provider: ConfigProvider) : ConfigBinding {
    init {
        provider.hasKey("throwing.probe")
        error("boom")
    }
}

/** A ConfigBinding that also carries @ConfigPrefix: the binding constructor wins. */
@ConfigPrefix("both")
class BothBinding(provider: ConfigProvider) : ConfigBinding {
    val value = provider.getString("both.value", "b")
}

// ---- Types the generated binder must leave to ConfigBinder (and the reason) ----

@ConfigPrefix("unsupported")
class UnsupportedConfig(val set: Set<String>)

@ConfigPrefix("wrong")
class WrongListConfig(val numbers: List<Int>)

class MissingPrefixConfig(val orphan: String)

@ConfigPrefix("private")
class PrivateConstructorConfig private constructor(val a: String = "x") {
    companion object {
        fun make() = PrivateConstructorConfig()
    }
}

class BadShapeBinding(val a: Int) : ConfigBinding

@ConfigPrefix("hidden")
private class PrivateClassConfig(val a: String = "x")

fun privateClass(): Class<*> = PrivateClassConfig::class.java
