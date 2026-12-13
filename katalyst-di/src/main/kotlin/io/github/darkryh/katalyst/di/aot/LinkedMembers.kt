package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.invocation.getFromContainerOrNull
import io.github.darkryh.katalyst.discovery.model.MemberSection
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.PlanRoute
import org.slf4j.LoggerFactory
import java.lang.invoke.MethodType

private val logger = LoggerFactory.getLogger("AutoBindingRegistrar")

/** Property injection, and the routes and properties that the JVM keeps private to their class. */
internal class LinkedMembers(private val plan: LoadedPlan) {
    private val members = MemberSection(plan.data)

    /** Links precisely the planned method before Ktor can start installing routes. */
    fun route(route: PlanRoute, container: KatalystContainer): (Any) -> Unit {
        val key = Triple(route.owner, route.name, route.descriptor)
        val access = checkNotNull(members.exactRoutes[key]) { "Missing exact route member: ${route.owner}.${route.name}${route.descriptor}" }
        val owner = plan.type(route.owner).java
        val signature = memberType(owner, route.descriptor)
        val method = staticMember(owner, route.name, signature)
        val defaults = access.defaults?.let {
            staticMember(owner, "${route.name}\$default", memberType(owner, it))
        }
        return { receiver ->
            val args = resolveJvmArguments(
                access.parameters, signature.parameterList().drop(1), container, plan,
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
        for (property in members.properties[instance.javaClass.name].orEmpty()) {
            val type = plan.type(property.type)
            val ownerName = instance.javaClass.let { it.canonicalName ?: it.name }
            val value = container.getFromContainerOrNull(
                type, ownerDescription = "property '${property.name}' of $ownerName",
            ) ?: continue
            val initialized = try {
                read(property, instance) != null
            } catch (failure: Exception) {
                if (failure !is UninitializedPropertyAccessException) {
                    logger.debug("Could not read {} on {} before well-known injection: {}", property.name, ownerName, failure.message)
                }
                false
            }
            if (initialized) continue
            try {
                write(property, instance, value)
            } catch (failure: Exception) {
                logger.warn("Failed to assign {} on {}: {}", type.simpleName, ownerName, failure.message)
            }
        }
    }

    private fun read(property: MemberSection.PropertyAccess, instance: Any): Any? {
        if (property.readSite != PlanFormat.NO_CALL_SITE) return plan.readProperty(property.readSite, instance)
        val owner = plan.type(property.owner).java
        val type = plan.type(property.type).java
        val getter = property.getter?.let { virtualMember(owner, it, MethodType.methodType(type)) }
            ?: fieldGetter(owner, checkNotNull(property.field), type)
        return getter.invokeWithArguments(instance)
    }

    private fun write(property: MemberSection.PropertyAccess, instance: Any, value: Any) {
        if (property.writeSite != PlanFormat.NO_CALL_SITE) return plan.writeProperty(property.writeSite, instance, value)
        val owner = plan.type(property.owner).java
        val type = plan.type(property.type).java
        val setter = property.setter?.let { virtualMember(owner, it, MethodType.methodType(Void.TYPE, type)) }
            ?: fieldSetter(owner, checkNotNull(property.field), type)
        setter.invokeWithArguments(instance, value)
    }
}
