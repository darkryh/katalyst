package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.invocation.getFromContainerOrNull
import io.github.darkryh.katalyst.discovery.model.PlanDependency
import io.github.darkryh.katalyst.discovery.model.PlanRoute
import org.slf4j.LoggerFactory
import java.io.DataInputStream
import java.lang.invoke.MethodType

private const val SECTION = "di-members"
private val logger = LoggerFactory.getLogger("AutoBindingRegistrar")

internal class LinkedMembers(plan: LoadedPlan) {
    private val loader = plan.loader
    private val exactRoutes = mutableMapOf<Triple<String, String, String>, RouteAccess>()
    private val properties = mutableMapOf<String, List<PropertyAccess>>()

    init {
        plan.data.sections[SECTION]?.inputStream()?.let(::DataInputStream)?.use { input ->
            require(input.readInt() == 1) { "Unsupported linked DI member format" }
            repeat(input.count()) {
                val key = Triple(input.readUTF(), input.readUTF(), input.readUTF())
                val defaults = input.optionalUTF()
                val offset = input.readUnsignedByte().also { require(it <= 1) }
                val parameters = List(input.count()) {
                    PlanDependency(input.readUTF(), input.optionalUTF(), input.optionalUTF(),
                        input.readBoolean(), input.readBoolean(), open = true)
                }
                require(exactRoutes.put(key, RouteAccess(defaults, offset, parameters)) == null) {
                    "Duplicate exact route member: $key"
                }
            }
            repeat(input.count()) {
                val name = input.readUTF()
                val access = List(input.count()) {
                    PropertyAccess(input.readUTF(), input.readUTF(), input.readUTF(), input.optionalUTF(),
                        input.optionalUTF(), input.optionalUTF())
                }
                require(properties.put(name, access) == null) { "Duplicate property owner: $name" }
            }
            require(input.read() == -1) { "Unexpected trailing linked DI member data" }
        }
    }

    /** Links precisely the planned method before Ktor can start installing routes. */
    fun route(route: PlanRoute, container: KatalystContainer): (Any) -> Unit {
        val key = Triple(route.owner, route.name, route.descriptor)
        val access = checkNotNull(exactRoutes[key]) { "Missing exact route member: ${route.owner}.${route.name}${route.descriptor}" }
        val owner = Class.forName(route.owner, false, loader)
        val signature = memberType(owner, route.descriptor)
        val method = staticMember(owner, route.name, signature)
        val defaults = access.defaults?.let {
            staticMember(owner, "${route.name}\$default", memberType(owner, it))
        }
        return { receiver ->
            val args = resolveJvmArguments(
                access.parameters, signature.parameterList().drop(1), container, loader,
                maskOffset = access.maskOffset,
            ) { "route function ${route.owner}.${route.name}" }
            args.values.add(0, receiver)
            if (args.masks == null) {
                method.invokeWithArguments(args.values)
            } else {
                args.values.addAll(args.masks.toList())
                args.values.add(null)
                checkNotNull(defaults).invokeWithArguments(args.values)
            }
        }
    }

    fun inject(instance: Any, container: KatalystContainer) {
        for (property in properties[instance.javaClass.name].orEmpty()) {
            val owner = Class.forName(property.owner, false, loader)
            val type = Class.forName(property.type, false, loader)
            val ownerName = instance.javaClass.let { it.canonicalName ?: it.name }
            val value = container.getFromContainerOrNull(
                type.kotlin, ownerDescription = "property '${property.name}' of $ownerName",
            ) ?: continue
            val initialized = try {
                val getter = property.getter?.let { virtualMember(owner, it, MethodType.methodType(type)) }
                    ?: fieldGetter(owner, checkNotNull(property.field), type)
                getter.invokeWithArguments(instance) != null
            } catch (failure: Exception) {
                if (failure !is UninitializedPropertyAccessException) {
                    logger.debug("Could not read {} on {} before well-known injection: {}", property.name, ownerName, failure.message)
                }
                false
            }
            if (initialized) continue
            try {
                val setter = property.setter?.let { virtualMember(owner, it, MethodType.methodType(Void.TYPE, type)) }
                    ?: fieldSetter(owner, checkNotNull(property.field), type)
                setter.invokeWithArguments(instance, value)
            } catch (failure: Exception) {
                logger.warn("Failed to assign {} on {}: {}", type.simpleName, ownerName, failure.message)
            }
        }
    }

    private fun DataInputStream.count(): Int = readInt().also { require(it in 0..available()) }

    private fun DataInputStream.optionalUTF(): String? = if (readBoolean()) readUTF() else null

    private class RouteAccess(val defaults: String?, val maskOffset: Int, val parameters: List<PlanDependency>)

    private class PropertyAccess(
        val name: String,
        val owner: String,
        val type: String,
        val getter: String?,
        val setter: String?,
        val field: String?,
    )
}
