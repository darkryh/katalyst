package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.di.registry.RegistryManager
import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.di.registry.ResettableRegistry

/**
 * How an optional module (the scheduler, for one) reaches its own section of the boot plan that this bootstrap
 * selected. Core knows nothing about what a section contains: it is opaque bytes plus the generated classes the
 * module's build-side contributor wrote next to the plan. Empty whenever the bootstrap used runtime discovery (tests,
 * unsupported launch layouts, a disabled or rejected plan), which is exactly when a module must use its dynamic path.
 */
@KatalystInternalApi
object AotPlanAccess : ResettableRegistry {
    init { RegistryManager.register(this) }

    @Volatile
    private var plan: LoadedPlan? = null

    internal fun use(plan: LoadedPlan?) {
        this.plan = plan
    }

    /** The bytes of the plan section [id], or null when this boot is not on the AOT path or the plan has no such section. */
    fun section(id: String): ByteArray? = plan?.data?.sections?.get(id)

    /** Instantiates the generated class [className] (public, no-argument constructor) from the plan's class loader. */
    fun <T : Any> generated(className: String, type: Class<T>): T {
        val loader = checkNotNull(plan) { "no AOT plan is active" }.loader
        return Class.forName(className, true, loader).asSubclass(type).getDeclaredConstructor().newInstance()
    }

    /**
     * Makes [sections] (and generated classes defined by [loader]) the active plan, the way a selected plan would be.
     * For the tests of an optional module's plan consumer; a real boot only ever goes through [LoadedPlan.select].
     */
    fun installForTesting(sections: Map<String, ByteArray>, loader: ClassLoader) {
        plan = LoadedPlan(
            PlanData(emptyList(), Runtime.version().feature(), ClasspathSeal("", emptyList(), "", ""), emptyMap(), emptyList(),
                emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), sections),
            loader,
        )
    }

    override fun reset() {
        plan = null
    }
}
