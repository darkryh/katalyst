package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.config.spi.ConfigLoaderResolver
import io.github.darkryh.katalyst.config.spi.LaunchValue
import io.github.darkryh.katalyst.config.spi.applicationConfigOf
import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.config.ConfigSourceDiagnostics
import io.ktor.server.application.*
import io.ktor.server.config.ApplicationConfig
import io.ktor.server.config.ApplicationConfigValue
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.config.mergeWith
import io.ktor.server.engine.*
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Shared command-line/profile preparation used by every Katalyst server engine.
 *
 * The configuration layers, from lowest to highest precedence, follow Ktor's own order:
 *
 * 1. File configuration: the [layeredConfig][io.github.darkryh.katalyst.config.spi.ProfileAwareConfigLoader.layeredConfig]
 *    of the profile-aware loader on the classpath (packaged files, then the external directory),
 *    resolved with the same profile and placeholder rules as the application's configuration
 *    provider. When there is none, Katalyst adds no file layer and Ktor loads its own default
 *    configuration.
 * 2. JVM system properties that start with `ktor.`.
 * 3. Real `-P:key=value` options from the command line.
 *
 * `-port`, `-host`, `-sslPort`, `-sslKeyStore`, `-path`, `-watch` and `-jar` keep Ktor's meaning.
 * An explicit `-config=<file>` option means the caller chose the file layer: Katalyst then adds no
 * file layer of its own and leaves the arguments to Ktor untouched.
 */
object KatalystCommandLineConfig {
    /** The Ktor settings that decide how the engine is created; they are forwarded to Ktor as-is. */
    private val engineKeys = listOf(
        ConfigKeys.applicationIdPath,
        ConfigKeys.hostConfigPath,
        ConfigKeys.hostPortPath,
        ConfigKeys.hostWatchPaths,
        ConfigKeys.rootPathPath,
        ConfigKeys.hostSslPortPath,
        ConfigKeys.hostSslKeyStore,
        ConfigKeys.hostSslKeyAlias,
        ConfigKeys.hostSslKeyStorePassword,
        ConfigKeys.hostSslPrivateKeyPassword,
        ConfigKeys.hostSslTrustStore,
        ConfigKeys.hostSslTrustStorePassword,
        ConfigKeys.hostSslEnabledProtocols,
        ConfigKeys.developmentModeKey,
    )

    // CommandLineConfig in Ktor 3.6.2 uses these options over the corresponding application config keys.
    internal val engineOptions = mapOf(
        "-port" to ConfigKeys.hostPortPath,
        "-host" to ConfigKeys.hostConfigPath,
        "-sslPort" to ConfigKeys.hostSslPortPath,
        "-sslKeyStore" to ConfigKeys.hostSslKeyStore,
        "-path" to ConfigKeys.rootPathPath,
        "-watch" to ConfigKeys.hostWatchPaths,
    )

    private const val APPLICATION_MODULES = "ktor.application.modules"

    /**
     * Builds the [CommandLineConfig] an engine starts from. The environment's configuration never
     * contains `ktor.application.modules`: Katalyst installs its modules itself.
     *
     * @param ktorArgs command-line arguments with Katalyst's own flags already removed
     * @param force whether the server is configured from the command line only
     */
    fun prepare(ktorArgs: Array<String>, force: Boolean): CommandLineConfig =
        build(ktorArgs, layeredConfig(ktorArgs), force)

    /**
     * Resolves the file layer once, or returns `null` when the arguments choose their own
     * `-config=` file or no loader supplies a layered configuration. Configuration errors (a missing
     * profile, malformed YAML, an invalid directory) are thrown from here.
     */
    internal fun layeredConfig(ktorArgs: Array<String>): ApplicationConfig? =
        if (hasExplicitConfig(ktorArgs)) null else ConfigLoaderResolver.layeredConfig(launchValues(ktorArgs))

    /** Winning launch values and their source labels for resolving missing required file placeholders. */
    @KatalystInternalApi
    fun launchValues(ktorArgs: Array<String>): Map<String, LaunchValue> = buildMap {
        systemProperties().forEach { (key, value) -> put(key, LaunchValue(value, "system-property:$key")) }
        commandLineProperties(ktorArgs).forEach { (key, value) -> put(key, LaunchValue(value, "command-line:-P")) }
        ktorArgs.mapNotNull(::argumentPair).forEach { (option, value) ->
            engineOptions[option]?.let { key -> put(key, LaunchValue(value, "command-line:$option")) }
        }
    }

    /** Creates the engine configuration from arguments and the already resolved [layered] file layer. */
    internal fun build(ktorArgs: Array<String>, layered: ApplicationConfig?, force: Boolean): CommandLineConfig {
        if (layered == null) {
            val config = CommandLineConfig(ktorArgs)
            val hasModules = config.environment.config.propertyOrNull(APPLICATION_MODULES) != null
            return if (force || hasModules) withConfig(config, config.environment.config) else config
        }

        // Resolved placeholders already carry the winning launch value. Reapplying a list option
        // would turn its comma-split list into a scalar or truncate it to the supplied indices.
        val resolvedKeys = (layered as? ConfigSourceDiagnostics)?.sourceDiagnostics()?.provenance.orEmpty()
            .filterValues { it.startsWith("command-line:") || it.startsWith("system-property:") }.keys
        val replacedLists = resolvedKeys.filter { layered.propertyOrNull(it)?.type == ApplicationConfigValue.Type.LIST }
        fun alreadyResolved(key: String): Boolean = key in resolvedKeys || replacedLists.any { key.startsWith("$it.") }

        val config = layered
            .mergeWith(MapApplicationConfig(systemProperties().filterNot { (key, _) -> alreadyResolved(key) }))
            .mergeWith(MapApplicationConfig(commandLineProperties(ktorArgs).filterNot { (key, _) -> alreadyResolved(key) }))
        val engineArgs = ktorArgs.filterNot { arg -> commandLineProperty(arg)?.first?.let(::alreadyResolved) == true }
        // The empty `-config=` stops Ktor from loading a default file of its own; its connectors are
        // derived from the forwarded settings and the real arguments, which come last and win.
        val ktor = CommandLineConfig(arrayOf("-config=") + engineArguments(config) + engineArgs)
        return withConfig(ktor, config)
    }

    /** Whether Ktor would load a file from these arguments: it recognizes exactly `-config=`. */
    private fun hasExplicitConfig(ktorArgs: Array<String>): Boolean =
        ktorArgs.any { it.substringBefore('=', missingDelimiterValue = "") == "-config" }

    /** Ktor reads JVM system properties that start with `ktor.` above file configuration. */
    private fun systemProperties(): List<Pair<String, String>> = System.getProperties().mapNotNull { (key, value) ->
        if (key is String && value is String && key.startsWith("ktor.")) key to value else null
    }

    /** Ktor splits each argument at its first `=`; every `-P:` option is a property. */
    internal fun commandLineProperties(ktorArgs: Array<String>): List<Pair<String, String>> =
        ktorArgs.mapNotNull(::commandLineProperty)

    private fun commandLineProperty(arg: String): Pair<String, String>? =
        if (arg.startsWith("-P:")) argumentPair(arg)?.let { (key, value) -> key.removePrefix("-P:") to value } else null

    private fun argumentPair(arg: String): Pair<String, String>? {
        val separator = arg.indexOf('=')
        return if (separator < 0) null else arg.substring(0, separator) to arg.substring(separator + 1)
    }

    private fun engineArguments(config: ApplicationConfig): List<String> = engineKeys.flatMap { key ->
        val value = config.propertyOrNull(key)
        when (value?.type) {
            ApplicationConfigValue.Type.SINGLE -> listOf("-P:$key=${value.getString()}")
            ApplicationConfigValue.Type.LIST -> value.getList().let { items ->
                items.mapIndexed { index, item -> "-P:$key.$index=$item" } + "-P:$key.size=${items.size}"
            }
            else -> emptyList()
        }
    }

    /** Recreates [original] with [config] as the environment configuration, minus the application modules. */
    private fun withConfig(original: CommandLineConfig, config: ApplicationConfig): CommandLineConfig {
        val originalRoot = original.rootConfig
        val environment = applicationEnvironment {
            log = originalRoot.environment.log
            classLoader = originalRoot.environment.classLoader
            this.config = applicationConfigOf(config.toMap().withoutModules())
        }
        val root = serverConfig(environment) {
            rootPath = originalRoot.rootPath
            developmentMode = originalRoot.developmentMode
            watchPaths = readField<List<String>>(originalRoot, "watchPaths").orEmpty()
            parentCoroutineContext = readField<CoroutineContext>(originalRoot, "parentCoroutineContext")
                ?: EmptyCoroutineContext
        }
        return CommandLineConfig(root, original.engineConfig)
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.withoutModules(): Map<String, Any?> {
        val ktor = this["ktor"] as? Map<String, Any?> ?: return this
        val application = ktor["application"] as? Map<String, Any?> ?: return this
        return this + ("ktor" to (ktor + ("application" to (application - "modules"))))
    }

    private inline fun <reified T> readField(target: Any, name: String): T? = runCatching {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.get(target) as? T
    }.getOrNull()
}
