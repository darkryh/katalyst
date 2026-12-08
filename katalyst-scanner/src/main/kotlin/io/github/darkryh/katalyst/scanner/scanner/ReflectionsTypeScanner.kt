package io.github.darkryh.katalyst.scanner.scanner

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.scanner.core.DiscoveryConfig
import io.github.darkryh.katalyst.scanner.core.DiscoveryMetadata
import io.github.darkryh.katalyst.scanner.core.DiscoveryPredicate
import io.github.darkryh.katalyst.scanner.core.EmptyDiscoverySeverity
import io.github.darkryh.katalyst.scanner.core.TypeDiscovery
import io.github.darkryh.katalyst.scanner.index.BootClasspathIndex
import org.reflections.Reflections
import org.reflections.util.ClasspathHelper
import org.reflections.util.ConfigurationBuilder
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * Generic implementation of TypeDiscovery using the Reflections library.
 *
 * This implementation:
 * - Scans the classpath for implementations of a base type
 * - Applies optional predicates to filter results
 * - Provides metadata about discovered types
 * - Handles errors gracefully with optional callbacks
 *
 * **Type Parameter T:**
 * - The base type or marker interface that discovered classes must implement/extend
 * - Must be a valid class or interface available on the classpath
 *
 * **Usage Examples:**
 * ```kotlin
 * // Basic usage: discover all Service implementations
 * val scanner = ReflectionsTypeScanner<Service>(
 *     baseType = Service::class.java,
 *     scanPackages = listOf("com.ead.xtory")
 * )
 * val services = scanner.discover()
 *
 * // With predicate to exclude test classes
 * val scanner = ReflectionsTypeScanner<Service>(
 *     baseType = Service::class.java,
 *     scanPackages = listOf("com.ead.xtory"),
 *     predicate = DiscoveryPredicate { clazz ->
 *         !clazz.simpleName.startsWith("Test")
 *     }
 * )
 *
 * // Using configuration builder
 * val config = DiscoveryConfig.builder<Service>()
 *     .scanPackages("com.ead.xtory")
 *     .predicate(DiscoveryPredicate { !it.simpleName.startsWith("Mock") })
 *     .onDiscover { clazz -> println("Found: ${clazz.simpleName}") }
 *     .build()
 * val scanner = ReflectionsTypeScanner(Service::class.java, config)
 * ```
 *
 * @param T The base type or marker interface
 * @param baseType The Class object for the base type
 * @param config Configuration for discovery (packages, predicates, callbacks)
 */
class ReflectionsTypeScanner<T>(
    private val baseType: Class<T>,
    private val config: DiscoveryConfig<T> = DiscoveryConfig()
) : TypeDiscovery<T> {

    constructor(
        baseType: Class<T>,
        scanPackages: List<String> = emptyList(),
        predicate: DiscoveryPredicate<T>? = null
    ) : this(
        baseType,
        DiscoveryConfig(
            scanPackages = scanPackages,
            predicate = predicate
        )
    )

    private val logger = LoggerFactory.getLogger(ReflectionsTypeScanner::class.java)

    private var bootIndex: BootClasspathIndex? = null

    /**
     * Framework-internal: answers from the boot-scoped [index] instead of the per-package-set
     * cache, so the whole boot shares a single classpath scan. The index is only used when it was
     * built for exactly this scanner's packages and has not been released; otherwise the scanner
     * behaves as before.
     */
    @KatalystInternalApi
    fun usingIndex(index: BootClasspathIndex?): ReflectionsTypeScanner<T> = apply { bootIndex = index }

    companion object {
        /**
         * Cache of built [Reflections] indexes keyed by the set of packages scanned.
         *
         * Building a [Reflections] index performs a full classpath/package scan, which is
         * expensive. Bootstrap typically discovers many marker interfaces (e.g. Service,
         * Component, CrudRepository, Table, EventHandler, ...) against the same
         * scan-package-set, each via its own [ReflectionsTypeScanner] instance. Caching the
         * index here - shared across all instances - means the expensive scan happens once
         * per distinct scan-package-set and is reused by every subsequent [discover] call,
         * regardless of which marker type is being looked up.
         */
        private val reflectionsCache = ConcurrentHashMap<Set<String>, Reflections>()

        /**
         * Number of times a fresh classpath/package scan has actually been performed
         * (i.e. cache misses). Exposed internally so tests can prove that repeated
         * [discover] calls for the same scan-package-set reuse a single scan.
         */
        internal val scanBuildCount = java.util.concurrent.atomic.AtomicInteger(0)

        /** Clears the cached scanning index between application boots. */
        fun resetCache() {
            reflectionsCache.clear()
            scanBuildCount.set(0)
        }

        private fun reflectionsFor(scanPackages: List<String>): Reflections {
            val packageSetKey = scanPackages.toSet()
            return reflectionsCache.computeIfAbsent(packageSetKey) { packages ->
                scanBuildCount.incrementAndGet()
                if (packages.isEmpty()) {
                    Reflections(
                        ConfigurationBuilder()
                            .setUrls(ClasspathHelper.forClassLoader())
                    )
                } else {
                    Reflections(*packages.toTypedArray())
                }
            }
        }
    }

    override fun discover(): Set<Class<out T>> {
        return try {
            val startTime = System.currentTimeMillis()
            val scanMessage = if (config.scanPackages.isEmpty()) {
                "entire classpath"
            } else {
                config.scanPackages.joinToString(", ")
            }
            logger.debug("🔍 Scanning {} for {} implementations", scanMessage, baseType.simpleName)

            if (config.scanPackages.isEmpty()) {
                logger.debug("No packages specified - scanning entire classpath")
            } else {
                logger.debug("Scanning specified packages: {}", config.scanPackages.joinToString(", "))
            }

            // Reuse the cached index for this scan-package-set instead of performing a
            // brand-new classpath scan on every call (see reflectionsCache above).
            val index = bootIndex?.takeIf { !it.isClosed && it.isBuiltFor(config.scanPackages) }

            // Get all subtypes of the base type
            val candidates = (index?.subTypesOf(baseType) ?: reflectionsFor(config.scanPackages).getSubTypesOf(baseType))
                .filterNot { clazz ->
                    clazz.isAnonymousClass || clazz.isLocalClass || clazz.isSynthetic || clazz.canonicalName == null
                }
                .toSet()

            // Honour the configured package filters (excludePackages / includeSubPackages).
            // These are applied to the traversal result rather than to the Reflections index so
            // that the (expensive) index stays shareable across scanners with different filters.
            var implementations = candidates.filter { clazz -> matchesPackageFilters(clazz) }.toSet()

            val filteredOut = candidates.size - implementations.size
            if (filteredOut > 0) {
                logger.debug(
                    "Package filters removed {} candidate(s) (excludePackages={}, includeSubPackages={})",
                    filteredOut,
                    config.excludePackages,
                    config.includeSubPackages
                )
            }

            logger.info(
                "✓ Discovered {} {} implementation(s) in {} ms",
                implementations.size,
                baseType.simpleName,
                System.currentTimeMillis() - startTime
            )

            // Apply predicate if provided
            config.predicate?.let { predicate ->
                logger.debug("Applying predicate filter...")
                implementations = implementations.filter { clazz ->
                    predicate.matches(clazz)
                }.toSet()
                logger.debug("After predicate: {} implementation(s)", implementations.size)
            }

            // Log each found implementation
            implementations.forEach { impl ->
                logger.debug("  └─ Found: {}", impl.simpleName)
                config.onDiscover(impl)
            }

            if (implementations.isEmpty()) {
                val message = "No ${baseType.simpleName} implementations matched the discovery criteria"
                when (config.emptyResultSeverity) {
                    EmptyDiscoverySeverity.DEBUG -> logger.debug(message)
                    EmptyDiscoverySeverity.INFO -> logger.info(message)
                    EmptyDiscoverySeverity.WARN -> logger.warn(message)
                    EmptyDiscoverySeverity.ERROR -> logger.error(message)
                    EmptyDiscoverySeverity.NONE -> Unit
                }
            }

            implementations
        } catch (e: Exception) {
            logger.error("❌ Error scanning for {} implementations", baseType.simpleName, e)
            config.onError(e)
            throw e
        }
    }

    /**
     * Applies the configured package filters to a discovered type.
     *
     * - [DiscoveryConfig.excludePackages]: a type is dropped when its package *is* an excluded
     *   package or is nested under one. Matching is done on package boundaries, so excluding
     *   `com.acme.internal` does not drop `com.acme.internalapi`.
     * - [DiscoveryConfig.includeSubPackages]: when `false` (and at least one scan package is
     *   configured) only types declared *directly* in one of [DiscoveryConfig.scanPackages]
     *   survive; descendants are dropped. With no configured scan packages the whole classpath
     *   is scanned and there is no package to anchor the restriction to, so the flag is a no-op.
     *
     * Blank entries are ignored so a stray empty string in YAML/DSL config cannot silently
     * discard every discovered type.
     */
    private fun matchesPackageFilters(clazz: Class<*>): Boolean {
        val typePackage = clazz.packageName

        if (!config.includeSubPackages) {
            val roots = config.scanPackages.map { it.trim() }.filter { it.isNotEmpty() }
            if (roots.isNotEmpty() && roots.none { it == typePackage }) {
                return false
            }
        }

        val excluded = config.excludePackages.map { it.trim() }.filter { it.isNotEmpty() }
        return excluded.none { isSamePackageOrNested(typePackage, it) }
    }

    /** True when [typePackage] is [candidate] itself or one of its sub-packages. */
    private fun isSamePackageOrNested(typePackage: String, candidate: String): Boolean =
        typePackage == candidate || typePackage.startsWith("$candidate.")

    override fun discoverWithMetadata(): Map<Class<out T>, DiscoveryMetadata> {
        val discovered = discover()
        return discovered.associateWith { clazz ->
            DiscoveryMetadata.from(clazz)
        }
    }

    /**
     * Discovers all types with enhanced metadata including methods and type parameters.
     *
     * This method:
     * - Discovers all matching types
     * - Scans methods in each class (optional)
     * - Extracts generic type parameters (optional)
     * - Returns comprehensive metadata
     *
     * **Usage:**
     * ```kotlin
     * val scanner = ReflectionsTypeScanner<Repository<*, *>>(
     *     baseType = Repository::class.java,
     *     scanPackages = listOf("com.ead.repositories")
     * )
     *
     * val metadataMap = scanner.discoverWithEnhancedMetadata(
     *     baseType = Repository::class.java,  // To extract E and D types
     *     scanMethods = true,
     *     methodFilter = { metadata -> metadata.hasMethods() }
     * )
     * ```
     *
     * @param baseType The base type to extract generic parameters from (optional)
     * @param scanMethods Whether to scan and include methods in metadata (default: false)
     * @param methodFilter Optional filter for which methods to include
     * @return Map of discovered classes to their enhanced metadata
     */
    fun discoverWithEnhancedMetadata(
        baseType: Class<*>? = null,
        scanMethods: Boolean = false,
        methodFilter: (DiscoveryMetadata) -> Boolean = { true }
    ): Map<Class<out T>, DiscoveryMetadata> {
        val discovered = discover()
        val methodScanner = if (scanMethods) KotlinMethodScanner<T>() else null

        return discovered.associateWith { clazz ->
            val methods = methodScanner?.discoverMethodsInClass(clazz) ?: emptyList()

            DiscoveryMetadata.from(
                clazz = clazz,
                methods = methods,
                baseType = baseType
            )
        }.filterValues { metadata ->
            methodFilter(metadata)
        }
    }

    /**
     * Discovers methods in all discovered classes.
     *
     * **Usage:**
     * ```kotlin
     * val scanner = ReflectionsTypeScanner<RouteController>(...)
     * val classes = scanner.discover()
     * val routeMethods = scanner.discoverMethods(classes)
     * ```
     *
     * @param classes The classes to scan methods from
     * @param methodFilter Optional filter for methods
     * @return List of discovered method metadata
     */
    fun discoverMethods(
        classes: Set<Class<out T>>,
        methodFilter: (DiscoveryMetadata) -> Boolean = { true }
    ): List<DiscoveryMetadata> {
        val methodScanner = KotlinMethodScanner<T>()
        return classes.mapNotNull { clazz ->
            val methods = methodScanner.discoverMethodsInClass(clazz)
            if (methods.isNotEmpty()) {
                val metadata = DiscoveryMetadata.from(clazz, methods)
                metadata.takeIf { methodFilter(it) }
            } else {
                null
            }
        }
    }
}
