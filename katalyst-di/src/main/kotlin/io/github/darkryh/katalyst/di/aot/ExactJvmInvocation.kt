package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.invocation.resolveParameterValue
import io.github.darkryh.katalyst.discovery.model.PlanComponent
import io.github.darkryh.katalyst.discovery.model.PlanDependency
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.ConcurrentHashMap

private val caller = MethodHandles.lookup()

internal fun memberType(owner: Class<*>, descriptor: String): MethodType =
    MethodType.fromMethodDescriptorString(descriptor, owner.classLoader)

private inline fun accessibleMember(owner: Class<*>, find: MethodHandles.Lookup.() -> MethodHandle): MethodHandle =
    try {
        caller.find()
    } catch (_: IllegalAccessException) {
        MethodHandles.privateLookupIn(owner, caller).find()
    }

internal fun staticMember(owner: Class<*>, name: String, signature: MethodType): MethodHandle =
    accessibleMember(owner) { findStatic(owner, name, signature) }

internal fun virtualMember(owner: Class<*>, name: String, signature: MethodType): MethodHandle =
    accessibleMember(owner) { findVirtual(owner, name, signature) }

internal fun fieldGetter(owner: Class<*>, name: String, type: Class<*>): MethodHandle =
    accessibleMember(owner) { findGetter(owner, name, type) }

internal fun fieldSetter(owner: Class<*>, name: String, type: Class<*>): MethodHandle =
    accessibleMember(owner) { findSetter(owner, name, type) }

private class ConstructorCall(
    val ordinary: MethodHandle,
    val defaulted: MethodHandle?,
    val box: MethodHandle?,
    val parameterTypes: List<Class<*>>,
)

private val constructors = object : ClassValue<ConcurrentHashMap<Pair<String, Int>, ConstructorCall>>() {
    override fun computeValue(type: Class<*>) = ConcurrentHashMap<Pair<String, Int>, ConstructorCall>()
}

private val defaultMarker = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker", false, AotCallSites::class.java.classLoader)

internal fun LoadedPlan.invokeExactConstructor(component: PlanComponent, container: KatalystContainer): Any {
    val owner = type(component.name).java
    val descriptor = checkNotNull(component.constructorDescriptor) { "Missing constructor descriptor for ${component.name}" }
    val parameters = component.dependencies.filterNot { it.property }
    val maskCount = if (parameters.any { it.optional }) (parameters.size + 31) / 32 else 0
    val site = constructors.get(owner).computeIfAbsent(descriptor to maskCount) {
        val signature = memberType(owner, descriptor)
        val jvmParameters = signature.parameterList().take(parameters.size)
        val hasJvmMarker = signature.parameterCount() == parameters.size + 1 &&
            signature.lastParameterType() == defaultMarker
        require(signature.parameterCount() == parameters.size || hasJvmMarker) {
            "Unsupported constructor receiver or parameter layout for ${owner.name}$descriptor"
        }
        if (signature.returnType() == Void.TYPE) {
            val ordinary = accessibleMember(owner) { findConstructor(owner, signature) }
            val defaulted = if (maskCount == 0) null else {
                val types = jvmParameters + List(maskCount) { Int::class.javaPrimitiveType!! } + defaultMarker
                accessibleMember(owner) { findConstructor(owner, MethodType.methodType(Void.TYPE, types)) }
            }
            ConstructorCall(ordinary, defaulted, null, jvmParameters)
        } else {
            val ordinary = staticMember(owner, "constructor-impl", signature)
            val defaulted = if (maskCount == 0) null else staticMember(
                owner, "constructor-impl\$default",
                signature.appendParameterTypes(List(maskCount) { Int::class.javaPrimitiveType!! } + Any::class.java),
            )
            ConstructorCall(ordinary, defaulted, staticMember(owner, "box-impl",
                MethodType.methodType(owner, signature.returnType())), jvmParameters)
        }
    }
    val arguments = resolveJvmArguments(parameters, site.parameterTypes, container, owner.classLoader) {
        owner.kotlin.qualifiedName ?: owner.name
    }
    val member = if (arguments.masks != null) {
        arguments.values.addAll(arguments.masks.toList())
        arguments.values.add(null)
        checkNotNull(site.defaulted)
    } else {
        if (site.ordinary.type().parameterCount() > site.parameterTypes.size) arguments.values.add(null)
        site.ordinary
    }
    val value = member.invokeWithArguments(arguments.values)
    return if (site.box == null) value else site.box.invokeWithArguments(value)
}

internal class JvmArguments(val values: MutableList<Any?>, val masks: IntArray?)

internal fun resolveJvmArguments(
    parameters: List<PlanDependency>,
    argumentTypes: List<Class<*>>,
    container: KatalystContainer,
    loader: ClassLoader,
    maskOffset: Int = 0,
    owner: () -> String,
): JvmArguments {
    val arguments = ArrayList<Any?>(argumentTypes.size)
    var masks: IntArray? = null
    parameters.forEachIndexed { index, parameter ->
        val requested = Class.forName(parameter.type, false, loader)
        val argumentType = argumentTypes[index]
        val value = resolveParameterValue(
            container, requested.kotlin, parameter.name, parameter.qualifier, parameter.optional, parameter.nullable, owner,
        )
        when {
            value === AotSkipped -> {
                val words = masks ?: IntArray((parameters.size + maskOffset + 31) / 32).also { masks = it }
                val position = index + maskOffset
                words[position / 32] = words[position / 32] or (1 shl (position % 32))
                arguments.add(jvmDefault(argumentType))
            }
            value == null || argumentType.isAssignableFrom(requested) || argumentType.kotlin == requested.kotlin ->
                arguments.add(value)
            else -> arguments.add(virtualMember(requested, "unbox-impl", MethodType.methodType(argumentType)).invokeWithArguments(value))
        }
    }
    return JvmArguments(arguments, masks)
}

private fun jvmDefault(type: Class<*>): Any? = when (type) {
    Boolean::class.javaPrimitiveType -> false
    Char::class.javaPrimitiveType -> '\u0000'
    Byte::class.javaPrimitiveType -> 0.toByte()
    Short::class.javaPrimitiveType -> 0.toShort()
    Int::class.javaPrimitiveType -> 0
    Long::class.javaPrimitiveType -> 0L
    Float::class.javaPrimitiveType -> 0f
    Double::class.javaPrimitiveType -> 0.0
    else -> null
}
