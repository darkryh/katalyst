package io.github.darkryh.katalyst.scanner.index

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import org.reflections.Reflections
import org.reflections.scanners.Scanners
import org.reflections.util.ClasspathHelper
import org.reflections.util.ConfigurationBuilder
import org.reflections.util.FilterBuilder
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

/**
 * One classpath scan, shared by every discovery step of a single boot.
 *
 * Bootstrap used to run four independent Reflections scans over the same packages (component
 * types, configuration types, tables, route-function classes). This index performs the scan
 * once, with every scanner those consumers need, and answers generic structural questions:
 * subtypes of a type (transitive), types carrying an annotation, and the names of all types.
 * It knows nothing about Exposed, Ktor, configuration or any other optional module.
 *
 * **Two views, one scan.** The pre-existing consumers did not scan identically, and the index
 * reproduces each exactly:
 * - [subTypesOf] is the view of the component scanner (`Reflections(*packages)`): with no
 *   packages the whole classpath is indexed, and when no package resolves to any classpath
 *   root Reflections falls back to the whole classpath restricted by the package filter.
 * - the `*InPackages` methods are the view of the explicit-configuration consumers (config,
 *   tables, routes): they only ever look at the roots the packages resolve to, and answer
 *   empty when there are no packages or no such roots.
 *
 * The index is boot-scoped: build it once, hand it to the discovery steps, then [close] it. A
 * closed index drops its scan data and refuses further queries, so nothing about a boot stays
 * strongly reachable from static state.
 */
@KatalystInternalApi
class BootClasspathIndex private constructor(
    /** The (non-blank) packages this index was built for; empty means the whole classpath. */
    val scanPackages: List<String>,
    private val packageRootsResolved: Boolean,
    reflections: Reflections,
) : AutoCloseable {

    @Volatile
    private var reflections: Reflections? = reflections

    /** True when this index was built for exactly [packages] (order and duplicates ignored). */
    fun isBuiltFor(packages: Collection<String>): Boolean = scanPackages.toSet() == packages.toSet()

    val isClosed: Boolean get() = reflections == null

    private fun live(): Reflections =
        reflections ?: throw IllegalStateException("BootClasspathIndex was already released")

    /** Component-scanner view: transitive subtypes of [base], exactly as `Reflections(*packages)` answers. */
    fun <T> subTypesOf(base: Class<T>): Set<Class<out T>> = live().getSubTypesOf(base)

    /** Explicit-configuration view: transitive subtypes of [base]; empty without package roots. */
    fun <T> subTypesOfInPackages(base: Class<T>): Set<Class<out T>> =
        if (explicitViewAvailable()) live().getSubTypesOf(base) else emptySet()

    /** Explicit-configuration view: types annotated with [annotation] (and their subtypes, as Reflections does). */
    fun typesAnnotatedWithInPackages(annotation: Class<out Annotation>): Set<Class<*>> =
        if (explicitViewAvailable()) live().getTypesAnnotatedWith(annotation) else emptySet()

    /** Explicit-configuration view: names of every indexed type (and referenced supertypes). */
    fun typeNamesInPackages(): Set<String> =
        if (explicitViewAvailable()) live().getAll(Scanners.SubTypes) else emptySet()

    private fun explicitViewAvailable(): Boolean {
        live()
        return scanPackages.isNotEmpty() && packageRootsResolved
    }

    override fun close() {
        if (reflections != null) {
            reflections = null
            live.decrementAndGet()
        }
    }

    @KatalystInternalApi
    companion object {
        private val built = AtomicInteger(0)
        private val live = AtomicInteger(0)

        /** Number of indexes built since the last [resetStats]. Lets tests prove a boot scans once. */
        val buildCount: Int get() = built.get()

        /** Number of indexes built and not yet [close]d. Zero once a boot has released its index. */
        val liveCount: Int get() = live.get()

        fun resetStats() {
            built.set(0)
            live.set(0)
        }

        /** Performs the one scan for [scanPackages] (blank entries must already be removed). */
        fun build(scanPackages: List<String>): BootClasspathIndex {
            val packages = scanPackages.distinct()
            val rootUrls: List<URL> = packages.flatMap { ClasspathHelper.forPackage(it) }
            val rootsResolved = rootUrls.isNotEmpty()

            val config = ConfigurationBuilder()
                .setUrls(if (rootsResolved) rootUrls else ClasspathHelper.forClassLoader())
                // Object is kept in the index: route discovery needs every type, not only those
                // with a non-Object supertype. Queries for any other base type are unaffected.
                .setScanners(Scanners.TypesAnnotated, Scanners.SubTypes.filterResultsBy { _: String? -> true })
            if (packages.isNotEmpty()) {
                config.filterInputsBy(packages.fold(FilterBuilder()) { builder, pkg -> builder.includePackage(pkg) })
            }

            val reflections = Reflections(config)
            built.incrementAndGet()
            live.incrementAndGet()
            return BootClasspathIndex(packages, rootsResolved, reflections)
        }
    }
}
