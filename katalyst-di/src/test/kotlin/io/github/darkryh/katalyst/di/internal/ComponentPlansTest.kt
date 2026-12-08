package io.github.darkryh.katalyst.di.internal

import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Pins the cached construction plan (same constructor as [selectConstructor], computed once) and the
 * Java-reflection pre-filter that decides whether kotlin-reflect's `memberProperties` is needed.
 */
class ComponentPlansTest {

    @Test
    fun `plan holds the constructor selectConstructor chooses and is computed once`() {
        val plan = constructionPlanOf(PlanTarget::class)
        assertEquals(selectConstructor(PlanTarget::class), plan.constructor)
        assertSame(plan, constructionPlanOf(PlanTarget::class))
        assertEquals(listOf("a", "b"), plan.valueParameters.map { it.name })
        assertEquals(listOf(false, true), plan.valueParameters.map { it.isOptional })
    }

    @Test
    fun `plan for an interface has no constructor`() {
        assertNull(constructionPlanOf(Component::class).constructor)
    }

    @Test
    fun `pre-filter keeps classes that may declare a well-known property`() {
        assertTrue(mayDeclareWellKnownProperty(WithNullableVar::class.java))
        assertTrue(mayDeclareWellKnownProperty(WithPrivateVar::class.java))
        assertTrue(mayDeclareWellKnownProperty(WithLateinitVar::class.java))
        assertTrue(mayDeclareWellKnownProperty(WithInheritedVar::class.java))
        assertTrue(mayDeclareWellKnownProperty(WithoutBackingField::class.java))
        assertTrue(mayDeclareWellKnownProperty(WithInterfaceVar::class.java))
    }

    @Test
    fun `pre-filter skips classes with no such property`() {
        assertFalse(mayDeclareWellKnownProperty(Unrelated::class.java))
        assertFalse(mayDeclareWellKnownProperty(Component::class.java))
    }
}

private class PlanTarget(val a: Int, val b: Int = 2)
private class WithNullableVar { var tm: DatabaseTransactionManager? = null }
private class WithPrivateVar { private var tm: DatabaseTransactionManager? = null }
private class WithLateinitVar { lateinit var tm: DatabaseTransactionManager }
private open class BaseWithVar { var tm: DatabaseTransactionManager? = null }
private class WithInheritedVar : BaseWithVar()
private class WithoutBackingField {
    var tm: DatabaseTransactionManager?
        get() = null
        set(@Suppress("UNUSED_PARAMETER") value) {}
}
private interface HasVar { var tm: DatabaseTransactionManager? }
private class WithInterfaceVar : HasVar { override var tm: DatabaseTransactionManager? = null }
private class Unrelated(val name: String) { var count: Int = 0 }
