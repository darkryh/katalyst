package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.aot.spi.AotContext
import io.github.darkryh.katalyst.aot.spi.AotContribution
import io.github.darkryh.katalyst.aot.spi.AotContributor
import io.github.darkryh.katalyst.aot.spi.KotlinFacts
import org.objectweb.asm.tree.ClassNode
import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.util.ServiceLoader
import kotlin.metadata.KmClass
import kotlin.metadata.jvm.KotlinClassMetadata

/**
 * Loads optional-module contributors from their companion artifacts in an isolated class loader. The only packages
 * shared with the plugin are the SPI, the plan model, ASM and Kotlin (their types appear in the SPI's signatures);
 * every other class a contributor uses comes from its own artifacts, and none of it is ever visible to the
 * application's runtime classpath.
 */
internal class ContributorLoader(companions: List<File>) : AutoCloseable {
    private val loader = ContributorClassLoader(companions.map { it.toURI().toURL() }.toTypedArray(), javaClass.classLoader)

    val contributors: List<AotContributor> by lazy {
        ServiceLoader.load(AotContributor::class.java, loader).toList().sortedBy { it.id }
    }

    override fun close() = loader.close()

    private class ContributorClassLoader(urls: Array<URL>, private val shared: ClassLoader) : URLClassLoader(urls, ClassLoader.getPlatformClassLoader()) {
        private val sharedPrefixes = listOf(
            "io.github.darkryh.katalyst.aot.spi.", "io.github.darkryh.katalyst.discovery.model.",
            "io.github.darkryh.katalyst.conventions.", "org.objectweb.asm.", "kotlin.", "kotlinx.",
        )

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (sharedPrefixes.none { name.startsWith(it) }) return super.loadClass(name, resolve)
            return synchronized(getClassLoadingLock(name)) {
                (findLoadedClass(name) ?: shared.loadClass(name)).also { if (resolve) resolveClass(it) }
            }
        }
    }
}

/** The linked application as contributors see it. */
internal class LinkedContext(
    private val files: ClassFiles,
    override val roots: List<String>,
    override val categories: Map<String, List<String>>,
) : AotContext {
    override fun classNode(name: String): ClassNode? = files.facts(name)
    override fun classBytes(name: String): ByteArray? = files.bytes(name)
    override fun ancestors(name: String): Set<String> = files.ancestors(name)
    override fun kotlinClass(name: String): KmClass? =
        files.facts(name)?.let { (KotlinFacts.readMetadata(it) as? KotlinClassMetadata.Class)?.kmClass }
}

internal class ContributedSection(val id: String, val contribution: AotContribution)
