package io.github.darkryh.katalyst.config.yaml

import io.github.darkryh.katalyst.di.config.BootstrapArgs
import io.github.darkryh.katalyst.di.config.BootstrapArgsHolder
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path

/**
 * A launch environment made of a packaged classpath directory and an external configuration
 * directory. Packaged `application*.yaml` resources come only from [classpath], so the module's own
 * test resources never leak into a scenario, and every system property is restored afterwards.
 */
internal class LaunchFixture(root: Path) {
    val classpath: Path = Files.createDirectories(root.resolve("classpath"))
    val external: Path = Files.createDirectories(root.resolve("external"))

    fun packaged(name: String, content: String): Path = Files.writeString(classpath.resolve(name), content)

    fun external(name: String, content: String): Path = Files.writeString(external.resolve(name), content)

    fun <T> launch(
        profile: String? = null,
        useExternal: Boolean = true,
        properties: Map<String, String> = emptyMap(),
        args: Array<String>? = null,
        block: () -> T,
    ): T {
        val settings = mapOf(
            "katalyst.profile" to profile,
            "katalyst.config.dir" to external.toString().takeIf { useExternal },
        ) + properties
        val previous = settings.keys.associateWith(System::getProperty)
        fun apply(values: Map<String, String?>) = values.forEach { (key, value) ->
            if (value == null) System.clearProperty(key) else System.setProperty(key, value)
        }
        val thread = Thread.currentThread()
        val previousLoader = thread.contextClassLoader
        val previousArgs = BootstrapArgsHolder.current()
        val packagedResources = object : URLClassLoader(arrayOf(classpath.toUri().toURL()), previousLoader) {
            override fun getResource(name: String) =
                if (name.startsWith("application") && name.endsWith(".yaml")) findResource(name) else super.getResource(name)
        }
        return packagedResources.use {
            try {
                thread.contextClassLoader = it
                apply(settings)
                BootstrapArgsHolder.set(args?.let(BootstrapArgs::parse))
                block()
            } finally {
                BootstrapArgsHolder.set(previousArgs)
                apply(previous)
                thread.contextClassLoader = previousLoader
            }
        }
    }
}
