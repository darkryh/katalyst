package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.analysis.DependencyGraph
import io.github.darkryh.katalyst.di.analysis.DependencySource
import io.github.darkryh.katalyst.di.discovery.DiscoverySnapshot
import io.github.darkryh.katalyst.di.extension.ExtensionPoints
import io.github.darkryh.katalyst.di.feature.KatalystBeanEngine
import io.github.darkryh.katalyst.di.internal.AutoBindingRegistrar
import io.github.darkryh.katalyst.discovery.model.PlanFormat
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

/** Compares discovery, binding and ordering against the runtime scanner without starting the app. */
@KatalystInternalApi
object AotParity {
    @JvmStatic
    fun main(args: Array<String>) {
        val plan = LoadedPlan.load()
        val data = plan.data
        val roots = if (args.isEmpty()) data.roots.toTypedArray() else args
        require(roots.toSet() == data.roots.toSet()) { "Requested packages do not match the plan: ${data.roots}" }
        val engine = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(KatalystBeanEngine::class.java),
        ) { _, method, _ -> error("Parity discovery attempted to use the bean engine: ${method.name}") } as KatalystBeanEngine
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
        if (racing.isNotEmpty()) {
            println("Katalyst AOT parity note: ${racing.size} names occupy hash-colliding positions whose relative " +
                "order is scheduling-dependent in runtime discovery: ${racing.joinToString()}")
        }
        check(issues.isEmpty()) { issues.joinToString("\n", prefix = "Katalyst AOT parity failed:\n") }
        println("Katalyst AOT parity passed: ${data.components.size} components, ${data.routes.size} routes, " +
            "${data.tables.size} tables, ${data.configs.size} configs; " +
            "${data.components.count { it.factory != PlanFormat.NO_CALL_SITE }} direct constructor call sites, " +
            "${data.components.count { it.fallback != null }} reflective, " +
            "${data.components.count { it.injectProperties }} with property-injection candidates")
    }

    private object EmptyContainer : KatalystContainer {
        override fun <T : Any> get(type: KClass<T>, qualifier: String?): T = error("No bean for $type")
        override fun <T : Any> getOrNull(type: KClass<T>, qualifier: String?): T? = null
        override fun <T : Any> getAll(type: KClass<T>): List<T> = emptyList()
        override fun contains(type: KClass<*>, qualifier: String?): Boolean = false
    }
}
