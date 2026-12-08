package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.analysis.DependencyGraph
import io.github.darkryh.katalyst.di.analysis.DependencySource
import io.github.darkryh.katalyst.di.discovery.DiscoverySnapshot
import io.github.darkryh.katalyst.di.extension.ExtensionPoints
import io.github.darkryh.katalyst.di.feature.KatalystBeanEngine
import io.github.darkryh.katalyst.di.internal.AutoBindingRegistrar
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.di.internal.ComponentRegistrationOrchestrator
import io.github.darkryh.katalyst.di.internal.constructionPlanOf
import io.github.darkryh.katalyst.di.internal.mayDeclareWellKnownProperty
import io.github.darkryh.katalyst.di.internal.routeInstallOrder
import org.objectweb.asm.Type
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlin.jvm.javaObjectType
import kotlin.reflect.KClass
import kotlin.reflect.jvm.javaConstructor

internal data class RuntimeDiscovery(
    val snapshot: DiscoverySnapshot,
    val configs: Set<KClass<*>>,
    val tables: List<Class<*>>,
    val routes: List<Method>,
    val graph: DependencyGraph,
)

/**
 * Implemented by an optional module that consumes a plan section, so the discovery comparison tool can compare the section with what
 * that module's own runtime discovery decides for the same classes. Named by the `discoveryCheck` key of the module's
 * `META-INF/katalyst/aot-contributor.properties`.
 */
@KatalystInternalApi
interface AotSectionDiscoveryCheck {
    /** Returns the mismatches (empty when identical); [report] receives informational lines. */
    fun compare(section: ByteArray, categories: Map<String, List<Class<*>>>, report: (String) -> Unit): List<String>
}

/** Compares discovery, binding and ordering against the runtime scanner without starting the app. */
@KatalystInternalApi
object AotDiscoveryCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        val plan = LoadedPlan.load(args.takeIf { it.isNotEmpty() }?.let { DiscoveryRules.roots(it.asList()) })
        val data = plan.data
        val roots = if (args.isEmpty()) data.roots.toTypedArray() else args
        val engine = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(KatalystBeanEngine::class.java),
        ) { _, method, _ -> error("Runtime discovery attempted to use the bean engine: ${method.name}") } as KatalystBeanEngine
        val registrar = AutoBindingRegistrar(EmptyContainer, engine, roots)
        val runtime = ComponentRegistrationOrchestrator(EmptyContainer, engine, roots).inspectRuntimeDiscovery()
        val issues = mutableListOf<String>()
        fun compare(label: String, expected: Any?, actual: Any?) {
            if (expected != actual) issues += "$label\n  runtime: $expected\n  AOT:     $actual"
        }

        // Reflections indexes jars in parallel into hash sets, so two names that collide in a hash
        // bucket come out in a scheduling-dependent order (the runtime itself is not repeatable
        // there). Membership must match exactly; positions may differ only for such names.
        val racing = sortedSetOf<String>()
        val runtimeCategories = runtime.snapshot.categories.mapValues { (_, types) -> types.map { it.java.name } }
        compare("category names", runtimeCategories.keys, data.categories.keys)
        for ((category, expected) in runtimeCategories) {
            val actual = data.categories[category].orEmpty()
            if (expected.toSet() != actual.toSet() || expected.size != actual.size) {
                compare("category $category", expected, actual)
            } else {
                expected.indices.filter { expected[it] != actual[it] }.forEach { racing += expected[it]; racing += actual[it] }
            }
        }
        compare("configs", runtime.configs.map { it.java.name }, data.configs)
        compare("tables", runtime.tables.map(Class<*>::getName), data.tables)
        compare("routes", runtime.routes.map {
            listOf(it.declaringClass.name, it.name, Type.getMethodDescriptor(it), routeInstallOrder(it))
        }, data.routes.map { listOf(it.owner, it.name, it.descriptor, it.order) })
        compare("registration order", runtime.graph.topologicalSort().map { it.java.name }.filterNot(racing::contains),
            data.order.filterNot(racing::contains))
        compare("registration order membership", runtime.graph.topologicalSort().map { it.java.name }.toSet(),
            data.order.toSet())
        compare("primary keys", runtime.graph.nodes.keys.map { it.java.name }.toSet(), plan.components.keys)
        for ((type, node) in runtime.graph.nodes) {
            val name = type.java.name
            val row = plan.components[name] ?: continue
            val base = ExtensionPoints.all.first { type in runtime.snapshot.types(it.id) }
            val constructor = constructionPlanOf(type)
            compare("$name constructor", constructor.constructor?.javaConstructor?.let(Type::getConstructorDescriptor),
                row.constructorDescriptor)
            compare("$name secondary keys", registrar.computeSecondaryTypes(type, base.type).map { it.java.name },
                row.aliases)
            compare("$name multibindings", ExtensionPoints.all.filter {
                it.isMultiBinding && it.type.java.isAssignableFrom(type.java)
            }.map { it.type.javaObjectType.name }, row.multiBindings)
            compare("$name analyzer aliases", node.secondaryTypes.map { it.java.name }, row.analyzerAliases)
            compare("$name dependencies", node.dependencies.map {
                listOf(it.type.javaObjectType.name, it.parameterName, it.qualifierName, it.isOptional,
                    it.source == DependencySource.WELL_KNOWN_PROPERTY)
            }.toSet(), row.dependencies.map {
                listOf(it.type, it.name ?: "param", it.qualifier, it.optional, it.property)
            }.toSet())
            // The linker's pre-filter must be a superset of the runtime one: a component it rules out must be one
            // the runtime scan would also have skipped.
            compare("$name property injection skipped only when the runtime would skip it",
                true, row.injectProperties || !mayDeclareWellKnownProperty(type.java))
            compare("$name dependency edges", runtime.graph.getDependencies(type).map { it.javaObjectType.name }.toSet(),
                row.dependencies.filterNot { it.optional }.map { it.type }.toSet())
        }
        // Configuration binding: the generated binder and ConfigBinder, fed the same provider, must read the same keys in
        // the same order and end the same way (same instance, or the same failure) for every configuration type.
        var comparedBinders = 0
        for ((mode, label) in listOf(RecordingConfigProvider.ABSENT to "no keys", RecordingConfigProvider.EVERYTHING to "every key")) {
            val generated = plan.configBinders
            data.configs.forEachIndexed { index, name ->
                val site = data.configBinders[index]
                if (site == PlanFormat.NO_CALL_SITE) return@forEachIndexed
                val type = plan.type(name)
                val expected = RecordingConfigProvider(mode)
                val actual = RecordingConfigProvider(mode)
                val reflective = bindReflectively(type, expected)
                val direct = outcome { checkNotNull(generated).bind(site, actual) }
                compare("config $name ($label) provider calls", expected.calls, actual.calls)
                compare("config $name ($label) outcome", reflective, direct)
                comparedBinders++
            }
        }

        // Optional modules compare their own plan section with their own runtime discovery.
        val categories = data.categories.mapValues { (_, names) -> names.map { Class.forName(it, false, javaClass.classLoader) } }
        val descriptors = javaClass.classLoader.getResources("META-INF/katalyst/aot-contributor.properties").toList()
        for (url in descriptors.sortedBy { it.toString() }) {
            val properties = url.openStream().use { java.util.Properties().apply { load(it) } }
            val id = properties.getProperty("section") ?: continue
            val section = data.sections[id]
            val hook = properties.getProperty("discoveryCheck")
            if (section == null) {
                println("Katalyst AOT discovery check note: no '$id' section in the plan (the module uses its dynamic path)")
                continue
            }
            if (hook == null) continue
            val sectionCheck = Class.forName(hook, true, javaClass.classLoader).getDeclaredConstructor().newInstance() as AotSectionDiscoveryCheck
            issues += sectionCheck.compare(section, categories) { println("Katalyst AOT discovery check [$id]: $it") }.map { "[$id] $it" }
        }
        if (racing.isNotEmpty()) {
            println("Katalyst AOT discovery check note: ${racing.size} names occupy hash-colliding positions whose relative " +
                "order is scheduling-dependent in runtime discovery: ${racing.joinToString()}")
        }
        check(issues.isEmpty()) { issues.joinToString("\n", prefix = "Katalyst AOT discovery check failed:\n") }
        println("Katalyst AOT discovery check passed: ${data.components.size} components, ${data.routes.size} routes, " +
            "${data.tables.size} tables, ${data.configs.size} configs " +
            "(${data.configBinders.count { it != PlanFormat.NO_CALL_SITE }} generated binders, $comparedBinders compared); " +
            "${data.components.count { it.factory != PlanFormat.NO_CALL_SITE }} direct constructor call sites, " +
            "${data.components.count { it.fallback != null }} reflective, " +
            "${data.components.count { it.injectProperties }} with property-injection candidates")
    }

    private fun bindReflectively(type: KClass<*>, provider: ConfigProvider): String = outcome {
        val binderClass = Class.forName("io.github.darkryh.katalyst.config.provider.ConfigBinder")
        val binder = binderClass.getDeclaredField("INSTANCE").get(null)
        val isBinding = Class.forName("io.github.darkryh.katalyst.config.provider.ConfigBinding").isAssignableFrom(type.java)
        val method = binderClass.getDeclaredMethod(if (isBinding) "bindBinding" else "bind", KClass::class.java, ConfigProvider::class.java)
        try {
            method.invoke(binder, type, provider)
        } catch (error: java.lang.reflect.InvocationTargetException) {
            throw error.targetException
        }
    }

    /** A comparable description of a binding: the instance's type and value, or the failure with its causes. */
    private fun outcome(bind: () -> Any): String = try {
        val instance = bind()
        val describes = instance.javaClass.getMethod("toString").declaringClass != Any::class.java
        "bound ${instance.javaClass.name}" + if (describes) " $instance" else ""
    } catch (failure: Throwable) {
        generateSequence(failure) { it.cause }.take(4).joinToString(" <- ") { "${it.javaClass.name}: ${it.message}" }
    }

    /** Answers every read the way a configuration with [mode] would, and records the calls in order. */
    private class RecordingConfigProvider(private val mode: Int) : ConfigProvider {
        val calls = mutableListOf<String>()

        @Suppress("UNCHECKED_CAST")
        override fun <T> get(key: String, defaultValue: T?): T? {
            calls += "get $key"
            return if (mode == EVERYTHING) "1" as T else defaultValue
        }

        override fun getString(key: String, default: String): String = default.also { calls += "getString $key" }
        override fun getInt(key: String, default: Int): Int = default.also { calls += "getInt $key" }
        override fun getLong(key: String, default: Long): Long = default.also { calls += "getLong $key" }
        override fun getBoolean(key: String, default: Boolean): Boolean = default.also { calls += "getBoolean $key" }
        override fun getList(key: String, default: List<String>): List<String> = default.also { calls += "getList $key" }
        override fun hasKey(key: String): Boolean = (mode == EVERYTHING).also { calls += "hasKey $key" }
        override fun getAllKeys(): Set<String> = emptySet<String>().also { calls += "getAllKeys" }

        companion object {
            const val ABSENT = 0
            const val EVERYTHING = 1
        }
    }

    private object EmptyContainer : KatalystContainer {
        override fun <T : Any> get(type: KClass<T>, qualifier: String?): T = error("No bean for $type")
        override fun <T : Any> getOrNull(type: KClass<T>, qualifier: String?): T? = null
        override fun <T : Any> getAll(type: KClass<T>): List<T> = emptyList()
        override fun contains(type: KClass<*>, qualifier: String?): Boolean = false
    }
}
