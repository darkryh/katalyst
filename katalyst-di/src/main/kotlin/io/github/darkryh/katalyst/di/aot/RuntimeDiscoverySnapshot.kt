package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.analysis.ComponentOrderComputer
import io.github.darkryh.katalyst.di.extension.ExtensionPoints
import io.github.darkryh.katalyst.di.feature.KatalystBeanEngine
import io.github.darkryh.katalyst.di.internal.AutoBindingRegistrar
import io.github.darkryh.katalyst.di.internal.ComponentRegistrationOrchestrator
import io.github.darkryh.katalyst.di.internal.constructionPlanOf
import io.github.darkryh.katalyst.di.internal.mayDeclareWellKnownProperty
import io.github.darkryh.katalyst.di.internal.routeInstallOrder
import io.github.darkryh.katalyst.di.validation.DependencyValidator
import org.objectweb.asm.Type
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import kotlin.jvm.javaObjectType
import kotlin.reflect.KClass
import kotlin.reflect.jvm.javaConstructor

/** Records the legacy scanner's output for the discovery characterization fixtures. */
@KatalystInternalApi
object RuntimeDiscoverySnapshot {
    /** Writes a snapshot without loading an AOT plan or starting the application. */
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size >= 2) { "Usage: RuntimeDiscoverySnapshot <output> <scan package>..." }
        Files.writeString(Path.of(args.first()), capture(*args.drop(1).toTypedArray()))
    }

    /**
     * Reads discovery facts and records analyzer probes in occurrence order. When [container] is
     * absent, the analyzer sees no external bindings beyond its built-in platform contracts.
     */
    fun capture(vararg roots: String, container: KatalystContainer? = null): String {
        val probes = ProbeContainer(container)
        val engine = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(KatalystBeanEngine::class.java),
        ) { _, method, _ -> error("Discovery inspection attempted bean engine operation ${method.name}") } as KatalystBeanEngine
        val packages = arrayOf(*roots)
        val registrar = AutoBindingRegistrar(probes, engine, packages)
        val discovery = ComponentRegistrationOrchestrator(probes, engine, packages)
            .inspectRuntimeDiscovery()
        val graph = discovery.graph
        val validation = DependencyValidator(graph).validateAll()

        return buildString {
            appendLine("# discovery snapshot v1")
            appendLine("roots ${roots.joinToString()}")
            appendLine("probe container ${if (container == null) "empty" else "provided"}")
            for ((category, types) in discovery.snapshot.categories) {
                appendLine("category $category")
                types.forEach { appendLine("  ${it.java.name}") }
            }
            appendLine("tables")
            discovery.tables.forEach { appendLine("  ${it.name}") }
            appendLine("configs")
            discovery.configs.forEach { appendLine("  ${it.java.name}") }
            appendLine("routes")
            for (method in routesInSnapshotOrder(discovery.routes)) {
                appendLine("  ${routeInstallOrder(method)} ${method.declaringClass.name}.${method.name}${Type.getMethodDescriptor(method)}")
            }
            appendLine("binding nodes")
            for ((type, node) in graph.nodes) {
                val primary = ExtensionPoints.all.first { type in discovery.snapshot.types(it.id) }
                val plan = constructionPlanOf(type)
                val descriptor = plan.constructor?.javaConstructor?.let(Type::getConstructorDescriptor)
                appendLine("  ${type.java.name} constructor=$descriptor visibility=${plan.constructor?.visibility}" +
                    " instantiable=${node.isInstantiable} propertyCandidate=${mayDeclareWellKnownProperty(type.java)}")
                appendLine("    aliases=${registrar.computeSecondaryTypes(type, primary.type).typeNames()}")
                appendLine("    analyzer aliases=${node.secondaryTypes.typeNames()}")
                val multi = ExtensionPoints.all.filter { it.isMultiBinding && it.type.java.isAssignableFrom(type.java) }
                appendLine("    multibindings=${multi.map { it.type }.typeNames()}")
                for ((index, dependency) in node.dependencies.withIndex()) {
                    val nullable = plan.valueParameters.getOrNull(index)?.type?.isMarkedNullable
                    appendLine("    dependency ${dependency.parameterName} type=${dependency.type.javaObjectType.name}" +
                        " requested=${dependency.requestedType.javaObjectType.name} qualifier=${dependency.qualifierName}" +
                        " optional=${dependency.isOptional} nullable=$nullable deferred=${dependency.isDeferred}" +
                        " mode=${dependency.injectionMode} source=${dependency.source} resolvable=${dependency.isResolvable}")
                }
                appendLine("    edges=${graph.getDependencies(type).typeNames()}")
            }
            appendLine("analyzer probes")
            probes.calls.forEach { appendLine("  $it") }
            appendLine("validation ${if (validation.isValid) "passed" else "failed"}")
            for (error in validation.errors) {
                appendLine("  ${error.javaClass.simpleName} ${error.message.replace("\n", "\\n")}")
            }
            appendLine("computed order")
            try {
                ComponentOrderComputer(graph).computeOrder().forEach { appendLine("  ${it.java.name}") }
            } catch (error: IllegalStateException) {
                appendLine("  ${error.javaClass.name}: ${error.message}")
            }
        }
    }

    private fun routesInSnapshotOrder(routes: List<Method>): List<Method> {
        // Installation sorts by priority. Within a priority, preserve each owner's positions,
        // but use descriptors to order its methods because JVM declaredMethods order can vary.
        val byPriority = routes.sortedBy(::routeInstallOrder)
        val withinOwner = byPriority.groupBy { routeInstallOrder(it) to it.declaringClass }
            .mapValues { (_, methods) ->
                methods.sortedBy { it.name + Type.getMethodDescriptor(it) }.iterator()
            }
        return byPriority.map { withinOwner.getValue(routeInstallOrder(it) to it.declaringClass).next() }
    }

    private fun Iterable<KClass<*>>.typeNames() = joinToString { it.javaObjectType.name }

    private class ProbeContainer(private val delegate: KatalystContainer?) : KatalystContainer {
        val calls = mutableListOf<String>()

        override fun contains(type: KClass<*>, qualifier: String?): Boolean {
            val key = "contains ${type.javaObjectType.name} qualifier=$qualifier"
            return try {
                (delegate?.contains(type, qualifier) ?: false).also { calls += "$key -> $it" }
            } catch (error: Exception) {
                calls += "$key -> ${error.javaClass.name}: ${error.message}"
                throw error
            }
        }

        override fun <T : Any> get(type: KClass<T>, qualifier: String?): T =
            checkNotNull(delegate) { "Discovery inspection cannot resolve $type" }.get(type, qualifier)
        override fun <T : Any> getOrNull(type: KClass<T>, qualifier: String?): T? = delegate?.getOrNull(type, qualifier)
        override fun <T : Any> getAll(type: KClass<T>): List<T> = delegate?.getAll(type).orEmpty()
    }
}
