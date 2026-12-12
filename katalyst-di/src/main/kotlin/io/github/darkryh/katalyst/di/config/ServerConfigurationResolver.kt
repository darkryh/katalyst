package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.engine.*
import org.slf4j.Logger

/**
 * Resolves [ServerDeploymentConfiguration] by merging CLI args (Ktor-compatible)
 * with the explicitly configured [ConfigProvider] source.
 */
internal class ServerConfigurationResolver(
    private val bootstrapArgs: BootstrapArgs,
    private val logger: Logger,
    private val configurationSource: () -> ConfigProvider?
) {

    fun resolveDeployment(): ServerDeploymentConfiguration {
        val providers = buildProviders()

        if (providers.isEmpty()) {
            throw IllegalStateException(
                "No configuration source configured. Call enableYamlConfiguration() " +
                    "or configuration(customSource) in the katalystApplication block."
            )
        }

        val compositeProvider = providers.singleOrNull() ?: CompositeConfigProvider(providers)

        return try {
            val deployment = ServerDeploymentConfigurationLoader.loadConfig(compositeProvider)
            runCatching { ServerDeploymentConfigurationLoader.validate(deployment) }
                .onFailure { error ->
                    logger.warn("Server deployment configuration validation reported an issue: {}", error.message)
                }
            logger.info(
                "✓ Server deployment configuration resolved (host={}, port={}, source={})",
                deployment.host,
                deployment.port,
                describeSources(providers)
            )
            deployment
        } catch (error: Exception) {
            logger.error("Error loading server deployment configuration: {}", error.message)
            logger.debug("Full error while loading server deployment configuration", error)
            throw IllegalStateException("Failed to load server deployment configuration: ${error.message}", error)
        }
    }

    private fun buildProviders(): List<ConfigProvider> {
        val providers = mutableListOf<ConfigProvider>()

        resolveCommandLine()?.let { commandLine ->
            // The engine binds these connectors, so deployment reads exactly what the engine uses.
            providers += resolvedConnectors(commandLine.engineConfig.connectors)
            providers += ApplicationConfigProvider(commandLine.environment.config)
        }

        if (bootstrapArgs.forceCliConfig) {
            logger.info("Force CLI mode enabled for server configuration; skipping ConfigProvider fallback")
            return providers
        }

        resolveBootstrapProvider()?.let { providers += it }

        return providers
    }

    /**
     * Resolves the same arguments and file layer the engine will start from. Configuration errors
     * propagate; a launch Ktor cannot derive an engine from (no port) leaves deployment to the
     * configuration source.
     */
    private fun resolveCommandLine(): CommandLineConfig? {
        val args = bootstrapArgs.ktorArgs
        val layered = KatalystCommandLineConfig.layeredConfig(args)
        return runCatching { KatalystCommandLineConfig.build(args, layered, bootstrapArgs.forceCliConfig) }
            .onFailure { error ->
                logger.debug("Could not parse CLI args for server configuration: {}", error.message)
                logger.trace("Full CLI parsing failure", error)
            }.getOrNull()
    }

    private fun resolveBootstrapProvider(): ConfigProvider? {
        if (bootstrapArgs.forceCliConfig) {
            logger.info("Force mode enabled; skipping ConfigProvider bootstrap for server deployment")
            return null
        }
        return configurationSource()
    }

    private fun describeSources(providers: List<ConfigProvider>): String {
        return providers.joinToString(" + ") { provider ->
            provider::class.simpleName ?: "ConfigProvider"
        }
    }
}

/** The host and ports of the connectors the engine binds, under the deployment keys that describe them. */
private fun resolvedConnectors(connectors: List<EngineConnectorConfig>): ConfigProvider {
    val values = buildList {
        connectors.firstOrNull { it.type == ConnectorType.HTTP }?.let {
            add("ktor.deployment.host" to it.host)
            add("ktor.deployment.port" to it.port.toString())
        }
        connectors.firstOrNull { it.type == ConnectorType.HTTPS }?.let {
            if (none { it.first == "ktor.deployment.host" }) add("ktor.deployment.host" to it.host)
            add("ktor.deployment.sslPort" to it.port.toString())
        }
    }
    return ApplicationConfigProvider(MapApplicationConfig(*values.toTypedArray()))
}
