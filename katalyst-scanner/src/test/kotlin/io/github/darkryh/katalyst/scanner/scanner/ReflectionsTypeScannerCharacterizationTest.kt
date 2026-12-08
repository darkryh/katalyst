package io.github.darkryh.katalyst.scanner.scanner

import io.github.darkryh.katalyst.scanner.charfixtures.AbstractCharImpl
import io.github.darkryh.katalyst.scanner.charfixtures.CharFactory
import io.github.darkryh.katalyst.scanner.charfixtures.CharMarker
import io.github.darkryh.katalyst.scanner.charfixtures.CharOuter
import io.github.darkryh.katalyst.scanner.charfixtures.ConcreteCharImpl
import io.github.darkryh.katalyst.scanner.charfixtures.ObjectCharImpl
import io.github.darkryh.katalyst.scanner.charfixtures.SubCharMarker
import io.github.darkryh.katalyst.scanner.core.DiscoveryConfig
import io.github.darkryh.katalyst.scanner.pkgfilter.PackageFilterMarker
import io.github.darkryh.katalyst.scanner.pkgfilter.excluded.ExcludedService
import io.github.darkryh.katalyst.scanner.pkgfilter.excluded.deeper.DeeplyExcludedService
import io.github.darkryh.katalyst.scanner.pkgfilter.excludedish.PrefixLookalikeService
import io.github.darkryh.katalyst.scanner.pkgfilter.included.IncludedRootService
import io.github.darkryh.katalyst.scanner.pkgfilter.included.nested.IncludedNestedService
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pins what component scanning reports TODAY, so a later change of the scan mechanism (shared
 * classpath index, different Reflections configuration, ...) that alters discovery semantics fails
 * loudly. Package-filter semantics (excludePackages / includeSubPackages) are pinned separately in
 * [ReflectionsTypeScannerPackageFilterTest].
 */
class ReflectionsTypeScannerCharacterizationTest {

    private companion object {
        const val CHAR_PACKAGE = "io.github.darkryh.katalyst.scanner.charfixtures"
        const val PKGFILTER = "io.github.darkryh.katalyst.scanner.pkgfilter"

        val PRIVATE_IMPL: Class<*> = CharFactory.privateImpl()::class.java
    }

    @BeforeTest
    fun resetScannerCache() = ReflectionsTypeScanner.resetCache()

    private fun scanChar(packages: List<String> = listOf(CHAR_PACKAGE)): Set<Class<out CharMarker>> =
        ReflectionsTypeScanner(CharMarker::class.java, packages).discover()

    @Test
    fun `anonymous and local classes are never reported`() {
        val found = scanChar()
        val anonymous = CharFactory.anonymous()::class.java
        val local = CharFactory.local()::class.java

        assertTrue(anonymous.isAnonymousClass, "fixture sanity: anonymous")
        assertTrue(local.isLocalClass, "fixture sanity: local")
        assertFalse(anonymous in found)
        assertFalse(local in found)
        assertTrue(found.none { it.isAnonymousClass || it.isLocalClass || it.isSynthetic || it.canonicalName == null })
    }

    @Test
    fun `scanner itself reports abstract classes, interfaces, objects, nested and private classes`() {
        // The scanner does not filter on abstractness: the DI layer adds that as a predicate
        // (AutoBindingRegistrar.discoverConcreteTypes). Pinned so moving that filter is deliberate.
        assertEquals(
            setOf<Class<*>>(
                ConcreteCharImpl::class.java,
                AbstractCharImpl::class.java,
                SubCharMarker::class.java,
                ObjectCharImpl::class.java,
                CharOuter.NestedCharImpl::class.java,
                CharOuter.InnerCharImpl::class.java,
                PRIVATE_IMPL,
            ),
            scanChar(),
        )
    }

    @Test
    fun `the base type itself is not reported`() {
        assertFalse(CharMarker::class.java in scanChar())
    }

    @Test
    fun `a predicate is applied after discovery`() {
        val concreteOnly = ReflectionsTypeScanner(
            CharMarker::class.java,
            DiscoveryConfig(
                scanPackages = listOf(CHAR_PACKAGE),
                predicate = { clazz -> !java.lang.reflect.Modifier.isAbstract(clazz.modifiers) && !clazz.isInterface },
            ),
        ).discover()

        assertEquals(
            setOf<Class<*>>(
                ConcreteCharImpl::class.java,
                ObjectCharImpl::class.java,
                CharOuter.NestedCharImpl::class.java,
                CharOuter.InnerCharImpl::class.java,
                PRIVATE_IMPL,
            ),
            concreteOnly,
        )
    }

    @Test
    fun `scanning a package does not see types of other packages`() {
        assertEquals(emptySet(), ReflectionsTypeScanner(PackageFilterMarker::class.java, listOf(CHAR_PACKAGE)).discover())
    }

    /**
     * With no scan package the index is built from `ClasspathHelper.forClassLoader()`, which only
     * understands `URLClassLoader`s. On the JDK 9+ application class loader (not a URLClassLoader)
     * it therefore yields no URLs and the scan finds NOTHING. Pinned as-is: the framework relies on
     * explicit scan packages, and any change to this must be a deliberate decision.
     */
    @Test
    fun `empty scanPackages on the application class loader finds nothing`() {
        assertEquals(emptySet(), scanChar(emptyList()))
        assertEquals(emptySet(), ReflectionsTypeScanner(PackageFilterMarker::class.java, emptyList<String>()).discover())
    }

    @Test
    fun `empty scanPackages scans every URL of a URLClassLoader context class loader`() {
        val urls = System.getProperty("java.class.path")
            .split(java.io.File.pathSeparator)
            .filter { it.isNotBlank() }
            .map { java.io.File(it).toURI().toURL() }
            .toTypedArray()
        val thread = Thread.currentThread()
        val original = thread.contextClassLoader
        thread.contextClassLoader = java.net.URLClassLoader(urls, original)
        try {
            val everything = scanChar(emptyList())
            assertTrue(ConcreteCharImpl::class.java in everything)
            assertTrue(ObjectCharImpl::class.java in everything)

            // Types from an unrelated package are reachable too.
            ReflectionsTypeScanner.resetCache()
            val pkgFilter = ReflectionsTypeScanner(PackageFilterMarker::class.java, emptyList<String>()).discover()
            assertEquals(
                setOf<Class<*>>(
                    IncludedRootService::class.java,
                    IncludedNestedService::class.java,
                    ExcludedService::class.java,
                    DeeplyExcludedService::class.java,
                    PrefixLookalikeService::class.java,
                ),
                pkgFilter,
            )

            // includeSubPackages=false has no package to anchor to without scan packages: no-op.
            ReflectionsTypeScanner.resetCache()
            val config = DiscoveryConfig<PackageFilterMarker>(scanPackages = emptyList(), includeSubPackages = false)
            assertEquals(5, ReflectionsTypeScanner(PackageFilterMarker::class.java, config).discover().size)
        } finally {
            thread.contextClassLoader = original
            ReflectionsTypeScanner.resetCache()
        }
    }

    @Test
    fun `a scan package matches sub-packages but not lookalike sibling packages`() {
        val found = ReflectionsTypeScanner(PackageFilterMarker::class.java, listOf("$PKGFILTER.excluded")).discover()
        assertEquals(setOf<Class<*>>(ExcludedService::class.java, DeeplyExcludedService::class.java), found)
    }

    @Test
    fun `several scan packages are unioned`() {
        val found = ReflectionsTypeScanner(
            PackageFilterMarker::class.java,
            listOf("$PKGFILTER.included", "$PKGFILTER.excludedish"),
        ).discover()
        assertEquals(
            setOf<Class<*>>(
                IncludedRootService::class.java,
                IncludedNestedService::class.java,
                PrefixLookalikeService::class.java,
            ),
            found,
        )
    }
}
