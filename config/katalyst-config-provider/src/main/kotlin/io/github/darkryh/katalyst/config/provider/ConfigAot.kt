package io.github.darkryh.katalyst.config.provider

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.core.config.StableConfigProvider
import kotlin.time.Duration

/**
 * Runtime support for the binders the Katalyst AOT linker generates for `@ConfigPrefix` types. Each function is the
 * same step [ConfigBinder.bind] performs for one constructor parameter (presence check, raw read, conversion), built
 * on the same helpers, so a generated binder and the reflective one read the provider in the same order and fail with
 * the same messages. Not a stable API: only generated code calls it.
 */
@KatalystInternalApi
object ConfigAot {
    /** Marks an optional parameter whose key is absent: the Kotlin default must apply. */
    @JvmField
    val SKIPPED: Any = Any()

    /**
     * The raw value for one parameter: [SKIPPED] (absent, optional), `null` (absent, nullable) or the provider's value.
     * Throws the same exception [ConfigBinder.bind] does for a required key that is absent.
     */
    @JvmStatic
    fun read(provider: ConfigProvider, key: String, typeName: String?, parameter: String, optional: Boolean, nullable: Boolean): Any? {
        if (provider is StableConfigProvider) {
            provider.get<Any>(key)?.let { return it }
        } else if (provider.hasKey(key)) {
            return ConfigBinder.requireRaw(provider, key)
        }
        return when {
            optional -> {
                ConfigBinder.warnOnNearMiss(provider, key, typeName, parameter)
                SKIPPED
            }
            nullable -> null
            else -> throw ConfigValues.missingKey(key, typeName, parameter)
        }
    }

    /** Shares a lazy normalized key index across one synchronous binding pass for a stable provider. */
    fun <T> withBindingPhase(provider: ConfigProvider, bind: () -> T): T =
        ConfigBindingKeys.withPhase(provider, bind)

    @JvmStatic fun string(raw: Any?): Any? = if (raw === SKIPPED || raw == null) raw else raw.toString()

    @JvmStatic fun int(raw: Any?, key: String): Any? = if (raw === SKIPPED || raw == null) raw else parseInt(key, raw)

    @JvmStatic fun long(raw: Any?, key: String): Any? = if (raw === SKIPPED || raw == null) raw else parseLong(key, raw)

    @JvmStatic fun boolean(raw: Any?, key: String): Any? = if (raw === SKIPPED || raw == null) raw else parseBooleanValue(key, raw)

    @JvmStatic fun double(raw: Any?, key: String): Any? = if (raw === SKIPPED || raw == null) raw else ConfigValues.double(key, raw)

    @JvmStatic fun float(raw: Any?, key: String): Any? = if (raw === SKIPPED || raw == null) raw else ConfigValues.float(key, raw)

    /** A boxed `kotlin.time.Duration`; the generated code unboxes it for the (mangled) constructor. */
    @JvmStatic fun duration(raw: Any?, key: String): Any? = if (raw === SKIPPED || raw == null) raw else ConfigValues.duration(key, raw)

    @JvmStatic fun stringList(raw: Any?, key: String): Any? = if (raw === SKIPPED || raw == null) raw else ConfigValues.stringList(key, raw)

    @JvmStatic fun enum(raw: Any?, key: String, type: Class<*>): Any? =
        if (raw === SKIPPED || raw == null) raw else ConfigValues.enum(key, raw, type)

    /** Maps the skipped marker to null before a cast to an object parameter type. */
    @JvmStatic fun unskip(raw: Any?): Any? = if (raw === SKIPPED) null else raw

    @JvmStatic fun unInt(raw: Any?): Int = if (raw === SKIPPED) 0 else raw as Int

    @JvmStatic fun unLong(raw: Any?): Long = if (raw === SKIPPED) 0L else raw as Long

    @JvmStatic fun unBoolean(raw: Any?): Boolean = if (raw === SKIPPED) false else raw as Boolean

    @JvmStatic fun unDouble(raw: Any?): Double = if (raw === SKIPPED) 0.0 else raw as Double

    @JvmStatic fun unFloat(raw: Any?): Float = if (raw === SKIPPED) 0f else raw as Float

    /** A boxed duration (zero when the parameter keeps its default) for the generated code to unbox into the constructor's `long`. */
    @JvmStatic fun durationOrZero(raw: Any?): Any = if (raw === SKIPPED) Duration.ZERO else raw!!

    /** `1 shl bit` when the parameter keeps its Kotlin default, else 0. */
    @JvmStatic fun skipBit(raw: Any?, bit: Int): Int = if (raw === SKIPPED) bit else 0

    /** Same as [ConfigBinder.bind] reports a constructor failure (a data class `init { require(...) }`). */
    @JvmStatic fun invalid(typeName: String?, failure: Throwable): ConfigException =
        ConfigException("Invalid configuration $typeName: ${failure.message}", failure)

    /** Gives bindAll the constructor message and retains the original failure as its cause. */
    @JvmStatic fun bindingFailure(failure: Throwable): Exception =
        if (failure is Exception) failure else ConfigException(failure.message ?: failure.toString(), failure)
}
