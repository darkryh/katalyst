package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.invocation.ParameterResolver

/** Constructor call site emitted by the versioned AOT tool. */
@KatalystInternalApi
fun interface AotConstructor {
    fun create(container: KatalystContainer): Any
}

/** Route call site emitted by the versioned AOT tool, receiving the live Ktor receiver. */
@KatalystInternalApi
fun interface AotRouteInstaller {
    fun install(receiver: Any)
}

/** Applies the same resolution and failure policy as a reflective constructor call. */
@KatalystInternalApi
fun resolveAotParameter(
    container: KatalystContainer,
    type: Class<*>,
    name: String?,
    qualifier: String?,
    nullable: Boolean,
    owner: Class<*>,
): Any? {
    val ownerType = owner.kotlin
    return ParameterResolver(container).resolveRequired(
        type.kotlin, name, qualifier, nullable, ownerType.qualifiedName ?: ownerType.simpleName ?: "component",
    )
}
