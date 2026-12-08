package io.github.darkryh.katalyst.di.internal

import kotlin.reflect.KClass
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.full.primaryConstructor

internal fun <T : Any> selectConstructor(type: KClass<T>): KFunction<T>? =
    type.primaryConstructor ?: type.constructors.minByOrNull { constructor ->
        constructor.parameters.count { it.kind == KParameter.Kind.VALUE && !it.isOptional }
    }
