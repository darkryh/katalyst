package io.github.darkryh.katalyst.di.internal

import io.github.darkryh.katalyst.di.analysis.KnownPlatformTypes
import io.github.darkryh.katalyst.di.injection.InjectNamed
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import java.lang.reflect.Modifier
import kotlin.reflect.KClass
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.KType
import kotlin.reflect.full.findAnnotation

/**
 * Per-class construction facts resolved once and shared by the dependency analyzer and the
 * instantiation path, so kotlin-reflect resolves a component's constructor a single time.
 *
 * [constructor] is exactly what [selectConstructor] returns. Stored in a [ClassValue], the plan
 * lives and dies with its class: it pins no classloader and needs no reset on hot reload, where
 * reloaded classes are distinct [Class] objects.
 */
internal class ConstructionPlan(
    val constructor: KFunction<*>?,
) {
    /** The constructor's [KParameter.Kind.VALUE] parameters, in declaration order. */
    val valueParameters: List<ParameterPlan> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        constructor?.parameters
            ?.filter { it.kind == KParameter.Kind.VALUE }
            ?.map { ParameterPlan(it) }
            .orEmpty()
    }
}

internal class ParameterPlan(parameter: KParameter) {
    val name: String? = parameter.name
    val type: KType = parameter.type
    val isOptional: Boolean = parameter.isOptional
    val qualifierName: String? = parameter.findAnnotation<InjectNamed>()?.value
}

private val constructionPlans = object : ClassValue<ConstructionPlan>() {
    override fun computeValue(type: Class<*>): ConstructionPlan =
        ConstructionPlan(selectConstructor(type.kotlin))
}

internal fun constructionPlanOf(type: KClass<*>): ConstructionPlan = constructionPlans.get(type.java)

/**
 * Cheap Java-reflection answer to "could this class declare a property typed as one of the
 * well-known injectable services?", so kotlin-reflect's `memberProperties` is only paid for
 * classes that can match.
 *
 * The check is deliberately a superset of the kotlin-reflect predicate (exact classifier equality):
 * it matches by class name, over every field and every single-parameter method of the class, its
 * superclasses and all interfaces. A Kotlin `var` always exposes its type through a backing field
 * (also when private, where no setter exists) or through its setter; a `var` without a backing
 * field has a setter. Anything that might match returns true and takes the unchanged slow path.
 */
internal fun mayDeclareWellKnownProperty(type: Class<*>): Boolean = wellKnownPropertyCandidates.get(type)

private val wellKnownTypeNames: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
    buildSet {
        add(DatabaseTransactionManager::class.java.name)
        addAll(KnownPlatformTypes.schedulerServiceCandidates)
    }
}

private val wellKnownPropertyCandidates = object : ClassValue<Boolean>() {
    override fun computeValue(type: Class<*>): Boolean = scanForWellKnownTypes(type)
}

private fun scanForWellKnownTypes(root: Class<*>): Boolean {
    val names = wellKnownTypeNames
    val visited = HashSet<Class<*>>()
    val pending = ArrayDeque<Class<*>>()
    pending.add(root)
    while (pending.isNotEmpty()) {
        val current = pending.removeLast()
        if (current == Any::class.java || !visited.add(current)) continue
        try {
            if (current.declaredFields.any { !Modifier.isStatic(it.modifiers) && it.type.name in names }) return true
            if (current.declaredMethods.any { method ->
                    method.parameterCount == 1 && method.parameterTypes[0].name in names
                }
            ) {
                return true
            }
        } catch (_: Throwable) {
            // A class whose members cannot be introspected (missing optional dependency, linkage
            // error) cannot be ruled out; let the kotlin-reflect path decide, as before.
            return true
        }
        current.superclass?.let(pending::add)
        current.interfaces.forEach(pending::add)
    }
    return false
}
