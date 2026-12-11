package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.config.yaml.YamlConfigurationSource
import org.slf4j.LoggerFactory

/**
 * Starts the configuration of a launch the way the application does and prints what the engine binds,
 * what the application's deployment resolves, and the values of the keys named by `-Dprobe.keys` as the engine
 * and as the application's configuration provider see them.
 * Run by [PackagedLaunchTest] in a JVM of its own, whose environment and working directory it controls.
 */
fun main() {
    val engine = KatalystCommandLineConfig.prepare(emptyArray(), force = false)
    val provider = YamlConfigurationSource()
    val deployment = ServerConfigurationResolver(BootstrapArgs.parse(emptyArray()), LoggerFactory.getLogger("probe")) { provider }
        .resolveDeployment()
    val connector = engine.engineConfig.connectors.single()
    println("probe.engine=${connector.host}:${connector.port}")
    println("probe.deployment=${deployment.host}:${deployment.port}")
    System.getProperty("probe.keys").orEmpty().split(',').filter { it.isNotBlank() }.forEach { key ->
        println("probe.key.$key=${engine.environment.config.propertyOrNull(key)?.getString() ?: "<absent>"}")
        println("probe.provider.$key=${if (provider.hasKey(key)) provider.getString(key, "<default>") else "<absent>"}")
    }
}
