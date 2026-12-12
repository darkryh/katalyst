package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.invocation.resolveParameterValue
import kotlin.coroutines.Continuation

/**
 * The generated registry of an AOT-linked application: its class literals and direct access to constructors, routes,
 * tables and injectable properties, addressed by the indexes the boot plan records. A case names only its own class,
 * so using one loads no other.
 */
@KatalystInternalApi
interface AotCallSites {
    /** Constructs the component at [index], resolving each parameter through the container. */
    fun create(index: Int, container: KatalystContainer): Any

    /** Invokes the route function at [index] with the live Ktor receiver, resolving any other parameter. */
    fun install(index: Int, receiver: Any, container: KatalystContainer)

    /** The class at [index], loaded but not initialized. */
    fun type(index: Int): Class<*>

    /** The instance of the table at [index]. */
    fun table(index: Int): Any

    /** Reads the injectable property at [index]. */
    fun read(index: Int, instance: Any): Any?

    /** Assigns the injectable property at [index]. */
    fun write(index: Int, instance: Any, value: Any)
}

/**
 * The generated class binding configuration types directly (only written when at least one `@ConfigPrefix` or
 * `ConfigBinding` type qualifies). Index `i` is the plan's `configBinders[i]`; failures are the ones the reflective
 * binder raises.
 */
@KatalystInternalApi
interface AotConfigBinders {
    fun bind(index: Int, provider: ConfigProvider): Any
}

/**
 * Direct call sites an optional module's build-side contributor generated for its own plan section (for example the
 * scheduler's job-registering methods). A site resolves its parameters through the container exactly like a
 * constructor site and, for `suspend` methods, passes [continuation] on: the caller completes the call with
 * `suspendCoroutineUninterceptedOrReturn`.
 */
@KatalystInternalApi
interface AotMethodSites {
    fun invoke(index: Int, receiver: Any, container: KatalystContainer, continuation: Continuation<Any?>): Any?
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
): Any? = resolveParameterValue(container, type.kotlin, name, qualifier, optional, nullable) {
    val ownerType = owner.kotlin
    ownerType.qualifiedName ?: ownerType.simpleName ?: "component"
}

/** Same resolution as above for a call site that reports failures against a fixed description (a route or a scheduler method). */
@KatalystInternalApi
fun resolveAotParameter(
    container: KatalystContainer,
    type: Class<*>,
    name: String?,
    qualifier: String?,
    nullable: Boolean,
    optional: Boolean,
    ownerDescription: String,
): Any? = resolveParameterValue(container, type.kotlin, name, qualifier, optional, nullable) { ownerDescription }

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
