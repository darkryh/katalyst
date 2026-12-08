package io.github.darkryh.katalyst.di.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RouteClassScannerTest {

    private val loader = Thread.currentThread().contextClassLoader
    private val pkg = "katalyst.ditest.routechar"

    @Test
    fun `one pass collects DSL calls of every route-shaped method`() {
        val scan = assertNotNull(RouteClassScanner.scan("$pkg.QualifyingRoutesKt", loader))
        assertTrue(scan.hasRouteShapedMethod)
        val byName = scan.dslCallsByMethod.mapKeys { it.key.substringBefore('(') }
        assertEquals(setOf("katalystRouting"), byName["charRouteOne"])
        assertEquals(setOf("katalystMiddleware"), byName["charAppTwo"])
        assertEquals(setOf("katalystRouting"), byName["charRouteThree"])
    }

    @Test
    fun `a route-shaped method without DSL calls is recorded with an empty set`() {
        val scan = assertNotNull(RouteClassScanner.scan("$pkg.NoDslRoutesKt", loader))
        assertTrue(scan.hasRouteShapedMethod)
        assertTrue(scan.dslCallsByMethod.values.all { it.isEmpty() })
    }

    @Test
    fun `methods that cannot be route functions by shape are not recorded`() {
        val scan = assertNotNull(RouteClassScanner.scan("$pkg.WrongShapeRoutesKt", loader))
        val names = scan.dslCallsByMethod.keys.map { it.substringBefore('(') }
        assertFalse("charReturnsValue" in names)
        assertFalse("charNoParameters" in names)
        // Superset by design: an object-typed first parameter passes the shape test; the reflective
        // Route/Application check that follows is what rejects it.
        assertTrue("charWrongFirstParameter" in names)
    }

    @Test
    fun `an unreadable class file yields null so the caller falls back`() {
        assertNull(RouteClassScanner.scan("$pkg.DoesNotExistKt", loader))
    }
}
