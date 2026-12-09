package io.github.darkryh.katalyst.config.provider.charfixtures

import io.github.darkryh.katalyst.config.provider.ConfigBinding
import io.github.darkryh.katalyst.config.provider.ConfigPrefix
import io.github.darkryh.katalyst.core.config.ConfigProvider

/** Fixtures the manual-binding test of ConfigBinderTest binds by name (frozen order, including shapes that cannot bind). */
@ConfigPrefix("concrete")
data class ConcretePrefixed(val a: String = "x")

@ConfigPrefix("abstract")
abstract class AbstractPrefixed

@ConfigPrefix("iface")
interface InterfacePrefixed

class ConcreteBinding(provider: ConfigProvider) : ConfigBinding

abstract class AbstractBinding : ConfigBinding

interface SubBindingInterface : ConfigBinding

/** Both annotated AND a ConfigBinding: must be reported once. */
@ConfigPrefix("both")
class AnnotatedBinding(provider: ConfigProvider) : ConfigBinding

/** Neither annotated nor a binding: ignored. */
class UnrelatedConfigLike(val a: String = "x")

/** A nested concrete annotated class is found. */
class ConfigHolder {
    @ConfigPrefix("nested")
    class NestedPrefixed(val a: String = "x")
}

object ConfigFactory {
    /** Produces an anonymous ConfigBinding implementation. */
    fun anonymous(): ConfigBinding = object : ConfigBinding {}
}
