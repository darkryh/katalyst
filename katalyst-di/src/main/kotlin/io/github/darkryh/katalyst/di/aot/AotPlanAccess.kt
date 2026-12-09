package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.di.registry.RegistryManager
import io.github.darkryh.katalyst.di.registry.ResettableRegistry

/** Lets an optional module capture the sections and generated classes selected for one bootstrap. */
@KatalystInternalApi
object AotPlanAccess : ResettableRegistry {
    init { RegistryManager.register(this) }

    @Volatile
    private var active: BootPlan? = null

    internal fun use(plan: LoadedPlan?) {
        active = plan?.sections
    }

    /** Captures one boot. The handle remains consistent if another boot selects or resets the active plan. */
    fun current(): BootPlan? = active

    /** Immutable sections and the class loader that supplied their verified generated implementation. */
    class BootPlan internal constructor(sections: Map<String, ByteArray>, private val loader: ClassLoader, classes: Set<String>?) {
        private val sections = sections.mapValues { (_, bytes) -> bytes.copyOf() }
        private val generatedClasses = classes?.toSet()

        /** Returns a copy of the section bytes owned by this boot. */
        fun section(id: String): ByteArray? = sections[id]?.copyOf()

        /** Instantiates a verified generated class from this boot's loader. */
        fun <T : Any> generated(className: String, type: Class<T>): T {
            check(generatedClasses == null || className in generatedClasses) { "$className is outside the AOT generation" }
            return Class.forName(className, true, loader).asSubclass(type).getDeclaredConstructor().newInstance()
        }
    }

    @Deprecated("Capture current() once and read the section from that boot.")
    fun section(id: String): ByteArray? = current()?.section(id)

    @Deprecated("Capture current() once and use the same boot to read the section and load generated classes.")
    fun <T : Any> generated(className: String, type: Class<T>): T =
        checkNotNull(current()) { "no AOT plan is active" }.generated(className, type)

    /** Temporary internal API for separately compiled scheduler test fixtures. */
    @Deprecated("Use test fixtures that select a generated test plan.")
    @KatalystInternalApi
    fun installForTesting(sections: Map<String, ByteArray>, loader: ClassLoader) {
        active = BootPlan(sections, loader, null)
    }

    override fun reset() {
        active = null
    }
}
