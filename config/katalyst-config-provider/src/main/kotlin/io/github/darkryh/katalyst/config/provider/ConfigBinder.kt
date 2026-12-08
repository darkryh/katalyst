package io.github.darkryh.katalyst.config.provider

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.scanner.index.BootClasspathIndex
import org.reflections.Reflections
import org.reflections.scanners.Scanners
import org.reflections.util.ClasspathHelper
import org.reflections.util.ConfigurationBuilder
import org.reflections.util.FilterBuilder
import org.slf4j.LoggerFactory
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import kotlin.reflect.KClass
import kotlin.reflect.KParameter
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.isSubclassOf
import kotlin.reflect.full.primaryConstructor
import kotlin.time.Duration

/**
 * Reflective binder for configuration classes.
 *
 * Supports two binding styles, discovered automatically during component scanning:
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
    fun bind(type: KClass<*>, provider: ConfigProvider): Any {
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
                    "$prefix.${kebab(name)}"
                } else {
                    throw ConfigException(
                        "Config parameter ${type.simpleName}.$name needs @ConfigKey or class @ConfigPrefix"
                    )
                }

            if (!provider.hasKey(key)) {
                when {
                    param.isOptional -> {
                        warnOnNearMiss(provider, key, type.simpleName, name)
                        continue // let the Kotlin default apply
                    }
                    param.type.isMarkedNullable -> args[param] = null
                    else -> throw ConfigValues.missingKey(key, type.simpleName, name)
                }
                continue
            }

            val raw = requireRaw(provider, key)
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
        return ctor.call(provider)
    }

    /**
     * Discover all bindable configuration types in the given packages.
     *
     * Scans for both [ConfigPrefix]-annotated classes ([Scanners.TypesAnnotated]) and
     * [ConfigBinding] implementors ([Scanners.SubTypes]). Returns their union, excluding the
     * [ConfigBinding] interface itself and abstract classes.
     */
    fun discoverConfigTypes(scanPackages: Array<String>): Set<KClass<*>> {
        if (scanPackages.isEmpty()) {
            return emptySet()
        }

        val urls = scanPackages.flatMap { pkg -> ClasspathHelper.forPackage(pkg) }
        if (urls.isEmpty()) {
            return emptySet()
        }

        val filter = scanPackages.fold(FilterBuilder()) { builder, pkg ->
            builder.includePackage(pkg)
        }

        val config = ConfigurationBuilder()
            .setUrls(urls)
            .filterInputsBy(filter)
            .setScanners(Scanners.TypesAnnotated, Scanners.SubTypes)

        val reflections = Reflections(config)

        return collectConfigTypes(
            annotated = reflections.getTypesAnnotatedWith(ConfigPrefix::class.java),
            bindings = reflections.getSubTypesOf(ConfigBinding::class.java),
        )
    }

    /**
     * Framework-internal variant of [discoverConfigTypes] that answers from the boot-scoped
     * [index] instead of running its own classpath scan. Same results as the scanning overload
     * for the same packages.
     */
    @KatalystInternalApi
    fun discoverConfigTypes(scanPackages: Array<String>, index: BootClasspathIndex): Set<KClass<*>> {
        if (scanPackages.isEmpty()) {
            return emptySet()
        }
        // Same root resolution as the scanning overload (a cheap resource lookup, not a scan): a
        // classpath that cannot even be enumerated fails here exactly as it always did.
        if (scanPackages.flatMap { pkg -> ClasspathHelper.forPackage(pkg) }.isEmpty()) {
            return emptySet()
        }
        return collectConfigTypes(
            annotated = index.typesAnnotatedWithInPackages(ConfigPrefix::class.java),
            bindings = index.subTypesOfInPackages(ConfigBinding::class.java),
        )
    }

    private fun collectConfigTypes(annotated: Set<Class<*>>, bindings: Set<Class<out ConfigBinding>>): Set<KClass<*>> {
        val result = mutableSetOf<KClass<*>>()

        annotated.forEach { clazz ->
            if (isConcrete(clazz)) result += clazz.kotlin
        }

        bindings.forEach { clazz ->
            if (clazz != ConfigBinding::class.java && isConcrete(clazz)) result += clazz.kotlin
        }

        return result
    }

    /**
     * Discover, bind, and return every configuration instance keyed by its type.
     *
     * Convenience overload that runs [discoverConfigTypes] itself. Callers that already scanned
     * (e.g. DI bootstrap, which discovers config types once for dependency-graph pre-validation)
     * should call [bindAll] with that pre-discovered [Set] instead, to avoid a second classpath
     * scan.
     *
     * Fails fast: any single type that cannot be bound aborts the whole operation with a
     * [ConfigException] naming the offending type.
     */
    fun bindAll(scanPackages: Array<String>, provider: ConfigProvider): Map<KClass<*>, Any> =
        bindAll(discoverConfigTypes(scanPackages), provider)

    /**
     * Bind every configuration instance for an already-discovered set of types, keyed by type.
     *
     * Use this overload whenever the caller already has the result of [discoverConfigTypes] (or
     * an equivalent scan) on hand, instead of triggering a second, redundant classpath/Reflections
     * scan.
     *
     * Fails fast: any single type that cannot be bound aborts the whole operation with a
     * [ConfigException] naming the offending type.
     */
    fun bindAll(types: Set<KClass<*>>, provider: ConfigProvider): Map<KClass<*>, Any> {
        if (types.isEmpty()) {
            return emptyMap()
        }

        log.info("Discovered {} configuration type(s)", types.size)

        val result = LinkedHashMap<KClass<*>, Any>()
        for (type in types) {
            try {
                val instance = if (type.isSubclassOf(ConfigBinding::class)) {
                    @Suppress("UNCHECKED_CAST")
                    bindBinding(type as KClass<out ConfigBinding>, provider)
                } else {
                    bind(type, provider)
                }
                result[type] = instance
                log.debug("Bound configuration {}", type.simpleName)
            } catch (e: ConfigException) {
                throw ConfigException("Failed to bind configuration ${type.simpleName}: ${e.message}", e)
            } catch (e: Exception) {
                throw ConfigException("Failed to bind configuration ${type.simpleName}: ${e.message}", e)
            }
        }
        return result
    }

    internal fun requireRaw(provider: ConfigProvider, key: String): Any =
        provider.get<Any>(key)
            ?: throw ConfigException("Required configuration key '$key' is missing")

    private fun isConcrete(clazz: Class<*>): Boolean =
        !clazz.isInterface && !Modifier.isAbstract(clazz.modifiers)

    /**
     * camelCase -> kebab-case (e.g. webhookSecret -> webhook-secret, secretApiKey -> secret-api-key).
     */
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
        val wanted = normalizeKey(key)
        val nearMiss = runCatching {
            provider.getAllKeys().firstOrNull { it != key && normalizeKey(it) == wanted }
        }.getOrNull()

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

    /** Case- and separator-insensitive form, so `baseUrl`, `base_url` and `base-url` collapse. */
    private fun normalizeKey(key: String): String =
        key.lowercase().filter { it != '-' && it != '_' }

    internal fun kebab(name: String): String {
        return name.replace(Regex("([A-Z]+)([A-Z][a-z])"), "$1-$2")
            .replace(Regex("([a-z0-9])([A-Z])"), "$1-$2")
            .lowercase()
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
