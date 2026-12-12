package io.github.darkryh.katalyst.scheduler.lifecycle

import io.github.darkryh.katalyst.aot.spi.AotApplicationContext
import io.github.darkryh.katalyst.aot.spi.KotlinFacts
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.SchedulerSection
import io.github.darkryh.katalyst.scheduler.aot.SchedulerAotContributor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import java.io.File
import java.lang.invoke.MethodHandles
import java.util.concurrent.atomic.AtomicInteger
import kotlin.metadata.KmClass
import kotlin.metadata.jvm.KotlinClassMetadata

/** Runs the real build-side scheduler contributor over this module's compiled test classes. */
internal object SchedulerPlanSupport {
    private val testClasses: File = File(SchedulerPlanSupport::class.java.protectionDomain.codeSource.location.toURI())

    class Generated(val section: ByteArray, val classes: Map<String, ByteArray>, val decoded: SchedulerSection)

    /** Every concrete [Service] class compiled into this test source set (optionally limited to [only]). */
    fun serviceClasses(only: (String) -> Boolean = { true }): List<String> = testClasses.walkTopDown()
        .filter { it.isFile && it.name.endsWith(".class") }
        .map { it.relativeTo(testClasses).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.') }
        .filter(only)
        .sorted()
        .filter { name ->
            val type = runCatching { Class.forName(name, false, SchedulerPlanSupport::class.java.classLoader) }.getOrNull()
            type != null && Service::class.java.isAssignableFrom(type) &&
                !type.isInterface && !java.lang.reflect.Modifier.isAbstract(type.modifiers)
        }
        .toList()

    fun generate(
        services: List<String>,
        application: List<String> = emptyList(),
        roots: List<String> = listOf("io.github.darkryh.katalyst"),
    ): Generated {
        val context = ClasspathContext(services, application, roots)
        val contribution = checkNotNull(SchedulerAotContributor().contribute(context)) { "contributor produced nothing" }
        return Generated(contribution.section, contribution.classes, SchedulerSection.decode(contribution.section))
    }

    private val installations = AtomicInteger()

    /**
     * Installs the plan as a real boot would have selected it. Generated classes are defined by a child loader, except
     * the access helpers: the JVM grants package access only inside one loader, so they join the fixtures' own. A
     * loader defines a name once, hence a name of the same length for the helpers of each installation.
     */
    fun install(generated: Generated) {
        val prefix = PlanFormat.ACCESS_HELPER_PREFIX.substringBefore('$')
        val unique = prefix.dropLast(5) + "%05d".format(installations.incrementAndGet())
        fun String.renamed() = replace(prefix, unique)
        val classes = generated.classes.entries.associate { (name, bytes) ->
            name.renamed() to bytes.toString(Charsets.ISO_8859_1).renamed().toByteArray(Charsets.ISO_8859_1)
        }
        val parent = SchedulerPlanSupport::class.java.classLoader
        val (helpers, dispatch) = classes.entries.partition { unique in it.key && !it.key.startsWith(PlanFormat.GENERATED_PACKAGE.replace('.', '/')) }
        for ((name, bytes) in helpers) {
            val neighbour = generated.decoded.services.flatMap { it.methods }.mapNotNull { it.ref?.owner }
                .first { it.substringBeforeLast('/') == name.substringBeforeLast('/') }
            MethodHandles.privateLookupIn(Class.forName(neighbour.replace('/', '.'), false, parent), MethodHandles.lookup()).defineClass(bytes)
        }
        val isolated = dispatch.associate { it.key to it.value }
        val loader = object : ClassLoader(parent) {
            override fun findClass(name: String): Class<*> {
                val bytes = isolated[name.replace('.', '/')] ?: throw ClassNotFoundException(name)
                return defineClass(name, bytes, 0, bytes.size)
            }

            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (isolated.containsKey(name.replace('.', '/'))) {
                    synchronized(getClassLoadingLock(name)) { findLoadedClass(name) ?: findClass(name) }
                } else super.loadClass(name, resolve)
        }
        io.github.darkryh.katalyst.di.aot.AotPlanAccess.installForTesting(
            mapOf(SchedulerSection.ID to generated.section), loader,
        )
    }

    private class ClasspathContext(
        services: List<String>,
        private val application: List<String>,
        override val roots: List<String>,
    ) : AotApplicationContext {
        override fun applicationImplementations(marker: String): List<String> = application

        private val loader = SchedulerPlanSupport::class.java.classLoader
        override val categories: Map<String, List<String>> = mapOf("services" to services)

        override fun classBytes(name: String): ByteArray? =
            loader.getResourceAsStream(name.replace('.', '/') + ".class")?.use { it.readBytes() }

        override fun classNode(name: String): ClassNode? = classBytes(name)?.let { bytes ->
            ClassNode(Opcodes.ASM9).also { ClassReader(bytes).accept(it, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES) }
        }

        override fun ancestors(name: String): Set<String> {
            val result = linkedSetOf<String>()
            val pending = ArrayDeque<String>()
            classNode(name)?.let { pending += (listOfNotNull(it.superName) + it.interfaces).map { n -> n.replace('/', '.') } }
            while (pending.isNotEmpty()) {
                val next = pending.removeFirst()
                if (!result.add(next)) continue
                classNode(next)?.let { pending += (listOfNotNull(it.superName) + it.interfaces).map { n -> n.replace('/', '.') } }
            }
            return result
        }

        override fun kotlinClass(name: String): KmClass? =
            classNode(name)?.let { (KotlinFacts.readMetadata(it) as? KotlinClassMetadata.Class)?.kmClass }
    }
}
