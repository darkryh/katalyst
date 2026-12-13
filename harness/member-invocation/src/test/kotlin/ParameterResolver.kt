package io.github.darkryh.katalyst.di.invocation

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.aot.aotSkipBit
import io.github.darkryh.katalyst.di.aot.resolveAotParameter
import io.github.darkryh.katalyst.di.injection.InjectNamed
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.jvm.jvmErasure

/** The parameter rules a generated call must match, applied to a reflective Kotlin call. */
@OptIn(KatalystInternalApi::class)
class ParameterResolver(
    private val container: KatalystContainer
) {
    fun resolveParameters(
        function: KFunction<*>,
        suppliedParameters: Map<KParameter, Any?> = emptyMap(),
        ownerDescription: String
    ): Map<KParameter, Any?> {
        val args = suppliedParameters.toMutableMap()

        function.parameters.forEach { parameter ->
            if (parameter in args) return@forEach
            if (parameter.kind != KParameter.Kind.VALUE) return@forEach

            val resolved = resolveAotParameter(
                container, parameter.type.jvmErasure.java, parameter.name, parameter.findAnnotation<InjectNamed>()?.value,
                parameter.type.isMarkedNullable, parameter.isOptional, ownerDescription,
            )
            if (aotSkipBit(resolved, 1) == 0) args[parameter] = resolved
        }

        return args
    }
}
