package io.github.darkryh.katalyst.di.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Pins [selectConstructor]: the primary constructor wins when there is one (even if a secondary
 * constructor needs fewer arguments); otherwise the constructor with the fewest REQUIRED
 * (non-optional) value parameters is chosen.
 */
class ConstructorSelectionTest {

    @Test
    fun `primary constructor wins over a secondary with fewer parameters`() {
        val constructor = assertNotNull(selectConstructor(PrimaryAndSecondary::class))
        assertEquals(2, constructor.parameters.size)
    }

    @Test
    fun `without a primary constructor the one with the fewest required parameters wins`() {
        val constructor = assertNotNull(selectConstructor(SecondariesOnly::class))
        assertEquals(1, constructor.parameters.size)
        assertEquals("a", constructor.parameters.single().name)
    }

    @Test
    fun `optional parameters do not count as required`() {
        val constructor = assertNotNull(selectConstructor(OptionalsDoNotCount::class))
        // (x: Int = 1, y: Int = 2, z: Int = 3) has 0 required parameters and beats (a: Int).
        assertEquals(3, constructor.parameters.size)
    }

    @Test
    fun `a class with only a private primary constructor still selects it`() {
        assertNotNull(selectConstructor(PrivatePrimary::class))
    }

    @Test
    fun `an interface has no constructor`() {
        assertNull(selectConstructor(AnInterface::class))
    }
}

private class PrimaryAndSecondary(val a: Int, val b: Int) {
    constructor() : this(0, 0)
}

private class SecondariesOnly {
    constructor(a: Int, b: Int, c: Int)
    constructor(a: Int)
    constructor(x: Int, y: Int)
}

private class OptionalsDoNotCount {
    constructor(a: Int)
    constructor(x: Int = 1, y: Int = 2, z: Int = 3)
}

private class PrivatePrimary private constructor()

private interface AnInterface
