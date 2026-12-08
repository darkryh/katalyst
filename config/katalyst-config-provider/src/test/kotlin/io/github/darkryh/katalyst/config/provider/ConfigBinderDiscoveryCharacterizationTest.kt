package io.github.darkryh.katalyst.config.provider

import io.github.darkryh.katalyst.config.provider.charfixtures.AbstractBinding
import io.github.darkryh.katalyst.config.provider.charfixtures.AbstractPrefixed
import io.github.darkryh.katalyst.config.provider.charfixtures.AnnotatedBinding
import io.github.darkryh.katalyst.config.provider.charfixtures.ConcreteBinding
import io.github.darkryh.katalyst.config.provider.charfixtures.ConcretePrefixed
import io.github.darkryh.katalyst.config.provider.charfixtures.ConfigFactory
import io.github.darkryh.katalyst.config.provider.charfixtures.ConfigHolder
import io.github.darkryh.katalyst.config.provider.charfixtures.InterfacePrefixed
import io.github.darkryh.katalyst.config.provider.charfixtures.SubBindingInterface
import io.github.darkryh.katalyst.config.provider.charfixtures.UnrelatedConfigLike
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins [ConfigBinder.discoverConfigTypes] TODAY: the union of `@ConfigPrefix`-annotated classes and
 * [ConfigBinding] implementors, concrete only (abstract classes and interfaces are skipped), within
 * the given scan packages, with nothing scanned when no package is configured.
 */
class ConfigBinderDiscoveryCharacterizationTest {

    private val packageName = "io.github.darkryh.katalyst.config.provider.charfixtures"

    @Test
    fun `finds annotated and binding types, concrete only`() {
        val found = ConfigBinder.discoverConfigTypes(arrayOf(packageName))

        assertEquals(
            setOf(
                ConcretePrefixed::class,
                ConcreteBinding::class,
                AnnotatedBinding::class,
                ConfigHolder.NestedPrefixed::class,
                ConfigFactory.anonymous()::class, // see the anonymous-class test below
            ),
            found,
        )
    }

    @Test
    fun `abstract classes, interfaces and unrelated classes are skipped`() {
        val found = ConfigBinder.discoverConfigTypes(arrayOf(packageName))

        assertTrue(AbstractPrefixed::class !in found)
        assertTrue(InterfacePrefixed::class !in found)
        assertTrue(AbstractBinding::class !in found)
        assertTrue(SubBindingInterface::class !in found)
        assertTrue(UnrelatedConfigLike::class !in found)
        assertTrue(ConfigBinding::class !in found, "the ConfigBinding interface itself is excluded")
    }

    /**
     * Quirk pinned on purpose: unlike component scanning (which drops anonymous/local/synthetic
     * classes), config discovery only checks "not interface, not abstract", so an anonymous
     * ConfigBinding implementation is reported. Binding it would then fail (no primary constructor
     * taking a ConfigProvider). Any change here must be deliberate.
     */
    @Test
    fun `an anonymous ConfigBinding implementation is reported today`() {
        val anonymous = ConfigFactory.anonymous()::class
        assertTrue(anonymous.java.isAnonymousClass)
        assertTrue(anonymous in ConfigBinder.discoverConfigTypes(arrayOf(packageName)))
    }

    @Test
    fun `no scan packages means no discovery`() {
        assertEquals(emptySet(), ConfigBinder.discoverConfigTypes(emptyArray()))
    }

    @Test
    fun `a package with no matching types yields an empty set`() {
        assertEquals(emptySet(), ConfigBinder.discoverConfigTypes(arrayOf("io.github.darkryh.katalyst.config.provider.no_such_pkg")))
    }
}
