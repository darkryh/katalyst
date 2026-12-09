package io.github.darkryh.katalyst.di.feature

import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.core.di.get
import io.github.darkryh.katalyst.core.di.getAll
import io.github.darkryh.katalyst.core.di.getOrNull
import kotlin.reflect.KClass

/** Optional feature status for features that can be configured but inactive during a boot. */
interface KatalystFeatureDiagnostics {
    /** Whether the feature should appear in the enabled boot inventory. */
    val enabledForDiagnostics: Boolean
}

/**
 * Represents an optional Katalyst feature (scheduler, events, websockets, etc.)
 * that can be plugged into the bootstrap process when its module is on the classpath.
 *
 * Features contribute Katalyst-owned bean modules and use [KatalystBeanContext]
 * after bootstrap. Concrete DI engines, such as the Koin adapter, interpret
 * those definitions in adapter modules.
 */
interface KatalystFeature {
    /** Stable identifier mainly used for logging/debugging. */
    val id: String

    /**
     * Bean modules loaded during bootstrap before auto-discovery runs.
     */
    fun provideBeanModules(): List<KatalystBeanModule> = emptyList()

    /**
     * Optional hook executed after the bean container is fully initialized.
     */
    fun onReady(context: KatalystBeanContext) {}

    /**
     * Optional teardown, executed while the container and the connection pool are still alive.
     *
     * The counterpart to [onReady]. Until this existed a feature could only be torn down by the
     * bean engine closing its `AutoCloseable` singletons, which happens after Katalyst has already
     * begun dismantling itself — too late for anything that needs a working container, and with no
     * say in the order.
     *
     * Failures are logged and the remaining features are still stopped: a shutdown that abandons
     * the rest of its cleanup because one feature threw is worse than the throw.
     */
    fun onShutdown(context: KatalystBeanContext) {}
}

/**
 * Katalyst-owned bean module contributed by a feature.
 */
class KatalystBeanModule(
    val definitions: List<KatalystBeanDefinition>,
)

class KatalystBeanDefinition(
    val type: KClass<*>,
    val qualifier: String?,
    val provider: KatalystBeanContext.() -> Any,
)

/**
 * Katalyst-owned bean module builder.
 */
fun katalystBeanModule(configure: KatalystBeanModuleBuilder.() -> Unit): KatalystBeanModule {
    val builder = KatalystBeanModuleBuilder()
    builder.configure()
    return KatalystBeanModule(builder.definitions)
}

class KatalystBeanModuleBuilder internal constructor() {
    @PublishedApi
    internal val definitions = mutableListOf<KatalystBeanDefinition>()

    inline fun <reified T : Any> single(
        qualifier: String? = null,
        noinline provider: KatalystBeanContext.() -> T,
    ) {
        definitions += KatalystBeanDefinition(T::class, qualifier) { provider() }
    }
}

/**
 * Owns registration and lifecycle for the [KatalystContainer] used by an application.
 *
 * Bootstrap uses [KatalystContainer.contains] as a live resolution probe for each dependency
 * occurrence. Engines can materialize lazy beans during a probe and surface provider failures.
 * Constructor and route invocation resolve their own requests, including any named qualifiers.
 */
interface KatalystBeanEngine {
    val id: String

    fun start(
        modules: List<KatalystBeanModule>,
        allowOverrides: Boolean = false,
    ): KatalystContainer

    fun loadModules(
        modules: List<KatalystBeanModule>,
        allowOverrides: Boolean = false,
    )

    fun registerInstance(
        instance: Any,
        primaryType: KClass<*>,
        secondaryTypes: List<KClass<*>> = emptyList(),
        qualifier: String? = null,
    )

    fun currentOrNull(): KatalystContainer?

    fun stop()
}

object KatalystBeanEngines {
    @Volatile
    private var activeEngine: KatalystBeanEngine? = null

    fun activate(engine: KatalystBeanEngine): KatalystBeanEngine {
        activeEngine = engine
        return engine
    }

    fun activeOrNull(): KatalystBeanEngine? = activeEngine

    fun clearActive() {
        activeEngine = null
    }
}

/**
 * Framework-owned bean context exposed to features after bootstrap.
 */
class KatalystBeanContext(
    val container: KatalystContainer,
) {
    inline fun <reified T : Any> get(): T = container.get()

    inline fun <reified T : Any> getOrNull(): T? = container.getOrNull()

    inline fun <reified T : Any> getAll(): List<T> = container.getAll()
}
