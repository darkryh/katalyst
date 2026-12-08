package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.core.startup.StartupPhaseTimer
import io.github.darkryh.katalyst.di.analysis.ComponentNode
import io.github.darkryh.katalyst.di.analysis.Dependency
import io.github.darkryh.katalyst.di.analysis.DependencyGraph
import io.github.darkryh.katalyst.di.analysis.DependencySource
import io.github.darkryh.katalyst.di.analysis.KnownPlatformTypes
import io.github.darkryh.katalyst.di.exception.FatalDependencyValidationException
import io.github.darkryh.katalyst.di.validation.DependencyValidator
import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.discovery.model.PlanComponent
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.PlanRoute
import org.objectweb.asm.Type
import org.slf4j.LoggerFactory
import java.io.DataInputStream
import java.io.File
import java.net.JarURLConnection
import java.util.Collections
import kotlin.reflect.KClass

internal class LoadedPlan(val data: PlanData, private val loader: ClassLoader) {
    val components = data.components.associateBy { it.name }

    fun type(name: String): KClass<*> = Class.forName(name, false, loader).kotlin

    fun newInstance(component: PlanComponent, container: KatalystContainer): Any? =
        component.factory?.let { instantiate(it, AotConstructor::class.java).create(container) }

    fun routeInstaller(route: PlanRoute): AotRouteInstaller? =
        route.installer?.let { instantiate(it, AotRouteInstaller::class.java) }

    fun routeMethod(route: PlanRoute): java.lang.reflect.Method {
        val methods = type(route.owner).java.declaredMethods
        return methods.single { it.name == route.name && Type.getMethodDescriptor(it) == route.descriptor }
    }

    private fun <T> instantiate(name: String, contract: Class<T>): T =
        Class.forName(name, true, loader).asSubclass(contract).getDeclaredConstructor().newInstance()

    /**
     * Analyzer availability is by type, even for qualified parameters. Preserve its probes of
     * live bindings before the first bean is instantiated (a probe can materialize a lazy bean).
     */
    fun preflight(container: KatalystContainer, additionalTypes: Set<KClass<*>>) {
        val known = KnownPlatformTypes.alwaysAvailableContracts +
            KnownPlatformTypes.loadOptionalFeatureContracts(logger) + additionalTypes
        val prebound = known.mapTo(hashSetOf()) { it.java.name } + data.configs
        val failures = linkedMapOf<String, MutableList<Dependency>>()
        val transactionManager = KnownPlatformTypes.persistenceContracts.single {
            it.java.name.endsWith(".DatabaseTransactionManager")
        }
        for (component in data.components) {
            for (dependency in component.dependencies) {
                if (dependency.type in prebound) continue
                val type = type(dependency.type)
                if (type in known) continue
                val available = try {
                    container.contains(type)
                } catch (e: Exception) {
                    logger.debug("Type {} not directly available in container: {}", type.simpleName, e.message)
                    false
                }
                if ((!available && dependency.open && !dependency.optional && component.graph) ||
                    (type == transactionManager && dependency.open)
                ) {
                    val source = if (dependency.property) DependencySource.WELL_KNOWN_PROPERTY else DependencySource.CONSTRUCTOR
                    failures.getOrPut(component.name, ::mutableListOf) += Dependency(
                        type, dependency.name ?: "param", dependency.optional, available, source,
                        qualifierName = dependency.qualifier,
                    )
                }
            }
        }
        if (failures.isEmpty() && data.components.all { it.instantiable }) return

        val nodes = data.components.associate { component ->
            val type = type(component.name)
            type to ComponentNode(type, failures[component.name].orEmpty(), emptyList(), true, component.instantiable)
        }
        val graph = DependencyGraph(nodes, emptyMap(), emptyMap(), known + data.configs.map(::type))
        val validator = DependencyValidator(graph)
        val errors = validator.findMissingDependencies() + validator.findUninstantiableTypes() +
            validator.validateWellKnownProperties() + validator.validateSecondaryTypeBindings()
        throw FatalDependencyValidationException(errors, data.categories.mapValues { (_, names) ->
            names.mapTo(linkedSetOf(), ::type)
        })
    }

    companion object {
        private val logger = LoggerFactory.getLogger("KatalystAot")

        fun select(packages: Array<String>, testing: Boolean): LoadedPlan? {
            if (testing) {
                logger.info("Katalyst discovery path: runtime (test bootstrap)")
                return null
            }
            val strict = System.getProperty("katalyst.aot.strict").equals("true", true) ||
                System.getenv("KATALYST_AOT_STRICT").equals("true", true)
            val result = StartupPhaseTimer.measure("aot-plan-load") {
                runCatching {
                    check(!System.getProperty("katalyst.aot.enabled").equals("false", true)) { "disabled" }
                    check(packages.none { it.isBlank() }) { "blank scan package" }
                    load(DiscoveryRules.roots(packages.asList()))
                }
            }
            val plan = result.getOrElse { failure ->
                if (failure is Error && failure !is LinkageError) throw failure
                if (strict) {
                    logger.info("Katalyst discovery path: unavailable ({})", failure.message)
                    throw IllegalStateException("Katalyst AOT plan is required: ${failure.message}", failure)
                }
                logger.info("Katalyst discovery path: runtime ({})", failure.message)
                return null
            }
            logger.info("Katalyst discovery path: AOT")
            return plan
        }

        fun load(roots: List<String>? = null): LoadedPlan {
            val loader = Thread.currentThread().contextClassLoader
            check(loader == ClassLoader.getSystemClassLoader() && loader == LoadedPlan::class.java.classLoader) {
                "unsupported launch classloader"
            }
            val resources = Collections.list(loader.getResources(PlanFormat.RESOURCE))
            check(resources.size == 1) { if (resources.isEmpty()) "no plan found" else "multiple plans found" }
            val resource = resources.single()
            val data = resource.openStream().buffered().use { PlanFormat.read(DataInputStream(it)) }
            check(roots == null || roots == data.roots) {
                "scan packages $roots differ from plan packages ${data.roots}"
            }
            check(Runtime.version().feature() == data.javaVersion) {
                "JVM feature version ${Runtime.version().feature()} differs from plan version ${data.javaVersion}"
            }
            val origins = ClasspathSeal.launchClasspath()
            val split = origins.size - data.classpath.dependencies.size
            check(split > 0) { "runtime classpath is missing plan inputs" }
            val app = origins.take(split)
            val planOrigin = when (resource.protocol) {
                "jar" -> File((resource.openConnection() as JarURLConnection).jarFileURL.toURI())
                "file" -> generateSequence(File(resource.toURI())) { it.parentFile }
                    .drop(PlanFormat.RESOURCE.count { it == '/' } + 1).first()
                else -> error("unsupported plan URL protocol ${resource.protocol}")
            }
            check(planOrigin.canonicalFile in app) { "plan origin is outside the application classpath" }
            check(ClasspathSeal.compute(app, origins.drop(split), data.roots) == data.classpath) {
                "runtime classpath differs from the linked application"
            }
            return LoadedPlan(data, loader)
        }
    }
}
