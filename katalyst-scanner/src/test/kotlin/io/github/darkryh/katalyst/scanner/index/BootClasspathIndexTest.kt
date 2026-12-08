package io.github.darkryh.katalyst.scanner.index

import io.github.darkryh.katalyst.scanner.charfixtures.CharMarker
import io.github.darkryh.katalyst.scanner.charfixtures.ConcreteCharImpl
import io.github.darkryh.katalyst.scanner.scanner.ReflectionsTypeScanner
import org.reflections.Reflections
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BootClasspathIndexTest {

    private val pkg = "io.github.darkryh.katalyst.scanner.charfixtures"

    @BeforeTest
    fun reset() {
        BootClasspathIndex.resetStats()
        ReflectionsTypeScanner.resetCache()
    }

    @AfterTest
    fun cleanUp() = BootClasspathIndex.resetStats()

    @Test
    fun `index answers subtype queries exactly like Reflections for the same packages`() {
        BootClasspathIndex.build(listOf(pkg)).use { index ->
            assertEquals(Reflections(pkg).getSubTypesOf(CharMarker::class.java), index.subTypesOf(CharMarker::class.java))
            assertEquals(
                Reflections(pkg).getSubTypesOf(CharMarker::class.java),
                index.subTypesOfInPackages(CharMarker::class.java),
            )
            assertTrue(ConcreteCharImpl::class.java in index.subTypesOf(CharMarker::class.java))
        }
    }

    @Test
    fun `type names include classes that only extend Object`() {
        BootClasspathIndex.build(listOf(pkg)).use { index ->
            assertTrue("$pkg.CharFactory" in index.typeNamesInPackages())
        }
    }

    @Test
    fun `scanner answers from the index and does not scan on its own`() {
        BootClasspathIndex.build(listOf(pkg)).use { index ->
            val viaIndex = ReflectionsTypeScanner(CharMarker::class.java, listOf(pkg)).usingIndex(index).discover()
            assertEquals(0, ReflectionsTypeScanner.scanBuildCount.get(), "the scanner must not build its own scan")
            val standalone = ReflectionsTypeScanner(CharMarker::class.java, listOf(pkg)).discover()
            assertEquals(1, ReflectionsTypeScanner.scanBuildCount.get())
            assertEquals(standalone, viaIndex)
        }
    }

    @Test
    fun `an index built for other packages is ignored by the scanner`() {
        BootClasspathIndex.build(listOf("io.github.darkryh.katalyst.scanner.pkgfilter")).use { index ->
            val found = ReflectionsTypeScanner(CharMarker::class.java, listOf(pkg)).usingIndex(index).discover()
            assertTrue(ConcreteCharImpl::class.java in found)
            assertEquals(1, ReflectionsTypeScanner.scanBuildCount.get())
        }
    }

    @Test
    fun `explicit view is empty without packages while the component view scans the classpath`() {
        BootClasspathIndex.build(emptyList()).use { index ->
            assertEquals(emptySet(), index.subTypesOfInPackages(CharMarker::class.java))
            assertEquals(emptySet(), index.typeNamesInPackages())
            val legacy = Reflections(
                org.reflections.util.ConfigurationBuilder().setUrls(org.reflections.util.ClasspathHelper.forClassLoader()),
            )
            assertEquals(legacy.getSubTypesOf(CharMarker::class.java), index.subTypesOf(CharMarker::class.java))
        }
    }

    @Test
    fun `close releases the scan, is idempotent and refuses further queries`() {
        val index = BootClasspathIndex.build(listOf(pkg))
        assertEquals(1, BootClasspathIndex.buildCount)
        assertEquals(1, BootClasspathIndex.liveCount)
        index.close()
        index.close()
        assertEquals(0, BootClasspathIndex.liveCount)
        assertTrue(index.isClosed)
        assertFailsWith<IllegalStateException> { index.subTypesOf(CharMarker::class.java) }
    }
}
