package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.invocation.ParameterResolver

/**
 * The single generated class of an AOT-linked application: every direct constructor and route call site,
 * addressed by the indexes the boot plan records. One class means one class load, one definition and one
 * verification instead of one per component.
 */
@KatalystInternalApi
interface AotCallSites {
    /** Constructs the component at [index], resolving each parameter through the container. */
    fun create(index: Int, container: KatalystContainer): Any

    /** Invokes the route function at [index] with the live Ktor receiver. */
    fun install(index: Int, receiver: Any)
}

/** Marks an optional parameter that must keep its Kotlin default value. */
internal object AotSkipped

/** Applies the same resolution and failure policy as a reflective constructor call. */
@KatalystInternalApi
fun resolveAotParameter(
    container: KatalystContainer,
    type: Class<*>,
    name: String?,
    qualifier: String?,
    nullable: Boolean,
    optional: Boolean,
    owner: Class<*>,
): Any? = ParameterResolver(container).resolveAot(type.kotlin, name, qualifier, optional, nullable) {
    val ownerType = owner.kotlin
    ownerType.qualifiedName ?: ownerType.simpleName ?: "component"
}

/** `1 shl bit` when [value] is [AotSkipped], else 0: builds a `$default` constructor mask without branches. */
@KatalystInternalApi
fun aotSkipBit(value: Any?, bit: Int): Int = if (value === AotSkipped) bit else 0

@KatalystInternalApi
fun aotUnskip(value: Any?): Any? = if (value === AotSkipped) null else value

@KatalystInternalApi
fun aotUnskipBoolean(value: Any?): Boolean = if (value === AotSkipped) false else value as Boolean

@KatalystInternalApi
fun aotUnskipChar(value: Any?): Char = if (value === AotSkipped) '\u0000' else value as Char

@KatalystInternalApi
fun aotUnskipByte(value: Any?): Byte = if (value === AotSkipped) 0 else value as Byte

@KatalystInternalApi
fun aotUnskipShort(value: Any?): Short = if (value === AotSkipped) 0 else value as Short

@KatalystInternalApi
fun aotUnskipInt(value: Any?): Int = if (value === AotSkipped) 0 else value as Int

@KatalystInternalApi
fun aotUnskipLong(value: Any?): Long = if (value === AotSkipped) 0L else value as Long

@KatalystInternalApi
fun aotUnskipFloat(value: Any?): Float = if (value === AotSkipped) 0f else value as Float

@KatalystInternalApi
fun aotUnskipDouble(value: Any?): Double = if (value === AotSkipped) 0.0 else value as Double
