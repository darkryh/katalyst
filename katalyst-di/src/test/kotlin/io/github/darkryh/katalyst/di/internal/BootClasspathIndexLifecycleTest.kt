package io.github.darkryh.katalyst.di.internal

import io.github.darkryh.katalyst.di.registry.RegistryManager
import io.github.darkryh.katalyst.di.test.TestBeanEngine
import io.github.darkryh.katalyst.scanner.index.BootClasspathIndex
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** One boot scans the classpath once, and releases that scan when discovery is done. */
class BootClasspathIndexLifecycleTest {

    private lateinit var engine: TestBeanEngine

    @BeforeTest
    fun setUp() {
        RegistryManager.resetAll()
        BootClasspathIndex.resetStats()
        engine = TestBeanEngine()
        engine.start(emptyList(), allowOverrides = true)
    }

    @AfterTest
    fun tearDown() {
        RegistryManager.resetAll()
        engine.stop()
        BootClasspathIndex.resetStats()
    }

    private fun boot(vararg packages: String) {
        ComponentRegistrationOrchestrator(engine.container, engine, arrayOf(*packages)).registerAllWithValidation()
    }

    @Test
    fun `a boot builds exactly one classpath index`() {
        boot("katalyst.ditest.chartables", "katalyst.ditest.routechar")

        assertEquals(1, BootClasspathIndex.buildCount, "component, config, table and route discovery must share one scan")
    }

    @Test
    fun `the index is released once the boot's discovery has finished`() {
        boot("katalyst.ditest.chartables")
        assertEquals(0, BootClasspathIndex.liveCount)
    }

    @Test
    fun `the index is released even when the boot fails`() {
        runCatching { boot("katalyst.ditest.config") }
        assertEquals(0, BootClasspathIndex.liveCount)
    }

    @Test
    fun `a second boot scans again so hot reload sees fresh classes`() {
        boot("katalyst.ditest.chartables")
        RegistryManager.resetAll()
        boot("katalyst.ditest.chartables")
        assertEquals(2, BootClasspathIndex.buildCount)
        assertEquals(0, BootClasspathIndex.liveCount)
    }
}
