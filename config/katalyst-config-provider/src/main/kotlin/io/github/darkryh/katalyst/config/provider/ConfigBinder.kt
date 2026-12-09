package io.github.darkryh.katalyst.config.provider

import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.core.config.ConfigProvider
import org.slf4j.LoggerFactory
import java.lang.reflect.InvocationTargetException
import kotlin.reflect.KClass
import kotlin.reflect.KParameter
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.primaryConstructor
import kotlin.time.Duration

/**
 * Reflective binder for configuration classes.
 *
 * Applications do not call it: the build discovers the configuration classes in the scan packages and generates a
 * binder for each one (see the Katalyst Gradle plugin), reading the same keys, in the same order, with the same
 * conversions and failures as [bind]. It stays public as the manual API for binding a configuration class by hand
 * (for tests and for code that owns its own configuration objects), and it is the only runtime path that uses
 * Kotlin reflection (`kotlin-reflect` is a dependency of this artifact for that reason).
 *
 * Supports two binding styles:
 *
 *  - **Annotation-driven** — classes annotated with [ConfigPrefix] (with optional per-property
 *    [ConfigKey] overrides) are constructed by reading each primary-constructor property from
 *    the [ConfigProvider]. Data-class `init { require(...) }` validation runs automatically.
 *  - **Code escape hatch** — classes implementing [ConfigBinding] are constructed by calling
 *    their single-[ConfigProvider]-argument primary constructor.
 */
object ConfigBinder {

    private val log = LoggerFactory.getLogger(ConfigBinder::class.java)

    /**
     * Bind an annotation-driven configuration class ([ConfigPrefix]) from the provider.
     */
    fun bind(type: KClass<*>, provider: ConfigProvider): Any =
        ConfigAot.withBindingPhase(provider) { bindPrefixed(type, provider) }

    private fun bindPrefixed(type: KClass<*>, provider: ConfigProvider): Any {
        val ctor = type.primaryConstructor
            ?: throw ConfigException("Config type ${type.simpleName} has no primary constructor")

        val prefix = type.findAnnotation<ConfigPrefix>()?.value

        val args = mutableMapOf<KParameter, Any?>()

        for (param in ctor.parameters) {
            if (param.kind != KParameter.Kind.VALUE) continue
            val name = param.name
                ?: throw ConfigException("Config type ${type.simpleName} has an unnamed constructor parameter")

            val key = param.findAnnotation<ConfigKey>()?.value
                ?: if (prefix != null) {
                    "$prefix.${ConfigKeyNames.kebab(name)}"
                } else {
                    throw ConfigException(
                        "Config parameter ${type.simpleName}.$name needs @ConfigKey or class @ConfigPrefix"
                    )
                }

            val raw = ConfigAot.read(provider, key, type.simpleName, name, param.isOptional, param.type.isMarkedNullable)
            if (raw === ConfigAot.SKIPPED) continue
            if (raw == null) {
                args[param] = null
                continue
            }
            val classifier = param.type.classifier
            val value: Any? = when (classifier) {
                String::class -> raw.toString()
                Int::class -> parseInt(key, raw)
                Long::class -> parseLong(key, raw)
                Boolean::class -> parseBooleanValue(key, raw)
                Double::class -> ConfigValues.double(key, raw)
                Float::class -> ConfigValues.float(key, raw)
                Duration::class -> ConfigValues.duration(key, raw)
                List::class -> {
                    if (param.type.arguments.singleOrNull()?.type?.classifier != String::class)
                        throw ConfigException("Only List<String> is supported for '$key'")
                    ConfigValues.stringList(key, raw)
                }
                else -> if (classifier is KClass<*> && classifier.java.isEnum) {
                    ConfigValues.enum(key, raw, classifier.java)
                } else throw ConfigException(
                    "Unsupported configuration type '${(classifier as? KClass<*>)?.simpleName ?: classifier}' " +
                        "for ${type.simpleName}.$name"
                )
            }
            args[param] = value
        }

        return try {
            ctor.callBy(args)
        } catch (e: InvocationTargetException) {
            // Surface data-class `init { require(...) }` validation failures (and any other
            // constructor error) as a clean ConfigException naming the type, instead of leaking
            // the reflection wrapper.
            val cause = e.targetException ?: e
            throw ConfigException("Invalid configuration ${type.simpleName}: ${cause.message}", cause)
        }
    }

    /**
     * Bind a [ConfigBinding] implementor by calling its single-[ConfigProvider] constructor.
     */
    fun bindBinding(type: KClass<out ConfigBinding>, provider: ConfigProvider): ConfigBinding {
        val ctor = type.primaryConstructor?.takeIf { c ->
            c.parameters.size == 1 &&
                c.parameters[0].type.classifier == ConfigProvider::class
        } ?: throw ConfigException(
            "ConfigBinding ${type.simpleName} must declare a primary constructor taking a single ConfigProvider"
        )
        return try {
            ctor.call(provider)
        } catch (failure: InvocationTargetException) {
            throw ConfigAot.bindingFailure(failure.targetException)
        }
    }

    internal fun requireRaw(provider: ConfigProvider, key: String): Any =
        provider.get<Any>(key)
            ?: throw ConfigException("Required configuration key '$key' is missing")

    /**
     * Warn when a key is absent but the configuration carries one that *almost* matches.
     *
     * An optional property falling back to its Kotlin default is normal — most applications leave
     * most optional keys unset, so logging every one would be noise nobody reads. The dangerous
     * case is narrower and silent: the operator *did* write the setting, spelled it
     * `notification.baseUrl` instead of `notification.base-url`, and the framework quietly used the
     * default anyway. Nothing failed, nothing was logged, and the application ran with a value the
     * operator believes they overrode.
     *
     * So the signal is reserved for a near miss: some key in the configuration normalises to the
     * one that was looked for. Anything else stays at DEBUG.
     */
    internal fun warnOnNearMiss(
        provider: ConfigProvider,
        key: String,
        typeName: String?,
        paramName: String,
    ) {
        val nearMiss = ConfigBindingKeys.nearMiss(provider, key)

        if (nearMiss != null) {
            log.warn(
                "Configuration key '{}' is set but does not match the expected key '{}' for {}.{}; " +
                    "the default is being used instead. Keys are kebab-case: rename '{}' to '{}'.",
                nearMiss, key, typeName, paramName, nearMiss, key,
            )
        } else {
            log.debug(
                "No value for '{}'; using the declared default for {}.{}", key, typeName, paramName,
            )
        }
    }


}

/** Value conversions shared by [ConfigBinder]'s reflective path and the generated binders, so they cannot drift. */
internal object ConfigValues {
    fun missingKey(key: String, typeName: String?, parameter: String): ConfigException =
        ConfigException("Required configuration key '$key' is missing for $typeName.$parameter")

    fun double(key: String, raw: Any): Double =
        raw.toString().toDoubleOrNull() ?: throw ConfigException("Invalid value for '$key': '$raw'")

    fun float(key: String, raw: Any): Float =
        raw.toString().toFloatOrNull() ?: throw ConfigException("Invalid value for '$key': '$raw'")

    fun duration(key: String, raw: Any): Duration = try {
        Duration.parse(raw.toString())
    } catch (e: IllegalArgumentException) {
        throw ConfigException("Invalid duration for '$key': '$raw'", e)
    }

    fun stringList(key: String, raw: Any): List<String> = when (raw) {
        is List<*> -> raw.map { it?.toString() ?: "" }
        is String -> raw.split(',').map { it.trim() }
        else -> throw ConfigException("Invalid list for '$key': '$raw'")
    }

    fun enum(key: String, raw: Any, type: Class<*>): Any =
        type.enumConstants.firstOrNull { (it as Enum<*>).name.equals(raw.toString(), ignoreCase = true) }
            ?: throw ConfigException("Invalid enum value for '$key': '$raw'")
}
