package io.github.darkryh.katalyst.scheduler.lifecycle

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.di.aot.AotSectionDiscoveryCheck
import io.github.darkryh.katalyst.di.injection.InjectNamed
import io.github.darkryh.katalyst.discovery.model.SchedulerSection
import io.github.darkryh.katalyst.scheduler.job.SchedulerJobHandle
import org.objectweb.asm.Type
import kotlin.reflect.KParameter
import kotlin.reflect.KVisibility
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.functions
import kotlin.reflect.jvm.javaMethod
import kotlin.reflect.jvm.jvmErasure
import kotlin.jvm.javaObjectType

/**
 * Compares the scheduler section of the boot plan with what the scheduler's own runtime discovery decides for the same
 * service classes (kotlin-reflect candidates, the bytecode proof and the parameter shape of every direct call site).
 * A diagnostic for the discovery comparison harness; the boot path never calls it.
 */
@KatalystInternalApi
class SchedulerPlanDiscoveryCheck : AotSectionDiscoveryCheck {
    override fun compare(section: ByteArray, categories: Map<String, List<Class<*>>>, report: (String) -> Unit): List<String> {
        val plan = SchedulerSection.decode(section)
        val issues = mutableListOf<String>()
        val services = categories["services"].orEmpty().filter { Service::class.java.isAssignableFrom(it) }
        val byType = plan.services.associateBy { it.type }
        var candidates = 0
        var accepted = 0
        var direct = 0
        var privateOnes = 0
        val dynamic = mutableListOf<String>()
        for (type in services) {
            val record = byType[type.name]
            if (record == null) {
                dynamic += type.name
                continue
            }
            val kotlin = type.kotlin
            if (record.sortKey != (kotlin.qualifiedName ?: kotlin.simpleName ?: "")) {
                issues += "${type.name} sort key: runtime ${kotlin.qualifiedName ?: kotlin.simpleName} plan ${record.sortKey}"
            }
            if (record.simpleName != kotlin.simpleName) issues += "${type.name} simple name: runtime ${kotlin.simpleName} plan ${record.simpleName}"
            val functions = kotlin.functions.filter { SchedulerJobHandle::class.java.isAssignableFrom(it.returnType.jvmErasure.java) }
            val runtime = functions.associateBy { function ->
                Triple(function.name, function.javaMethod?.let(SchedulerMethodBytecodeValidator::refOf), function.visibility == KVisibility.PRIVATE)
            }
            val planned = record.methods.associateBy { Triple(it.name, it.ref, it.isPrivate) }
            if (runtime.keys != planned.keys) {
                issues += "${type.name} candidates: runtime ${runtime.keys.sortedBy { it.toString() }} plan ${planned.keys.sortedBy { it.toString() }}"
                continue
            }
            for ((key, function) in runtime) {
                val method = planned.getValue(key)
                candidates++
                if (method.isPrivate) {
                    privateOnes++
                    continue
                }
                val outcome = SchedulerMethodBytecodeValidator.validate(function.javaMethod ?: continue, type)
                if (outcome.valid != method.accepted) issues += "${type.name}.${method.name} accepted: runtime ${outcome.valid} plan ${method.accepted}"
                if (outcome.valid && outcome.visited != method.visited.toSet()) {
                    issues += "${type.name}.${method.name} visited methods differ: runtime ${outcome.visited} plan ${method.visited}"
                }
                if (outcome.valid) accepted++
                if (method.site >= 0) {
                    direct++
                    if (function.isSuspend != method.suspend) issues += "${type.name}.${method.name} suspend differs"
                    val parameters = function.parameters.filter { it.kind != KParameter.Kind.INSTANCE }
                    val shape = parameters.map {
                        val name = if (it.kind == KParameter.Kind.EXTENSION_RECEIVER) "extension receiver" else it.name
                        SchedulerSection.Parameter(it.type.jvmErasure.javaObjectType.name, name,
                            it.findAnnotation<InjectNamed>()?.value, it.type.isMarkedNullable)
                    }
                    if (shape != method.parameters) {
                        issues += "${type.name}.${method.name} parameters: runtime $shape plan ${method.parameters}"
                    }
                    if (Type.getArgumentTypes(key.second!!.descriptor).size - (if (method.suspend) 1 else 0) != parameters.size) {
                        issues += "${type.name}.${method.name} parameter count differs from the JVM descriptor"
                    }
                }
            }
        }
        report("${plan.services.size} service(s) planned (${dynamic.size} left to runtime discovery), $candidates candidate method(s) " +
            "of which $privateOnes private, $accepted accepted by the bytecode proof, $direct with a direct call site")
        if (dynamic.isNotEmpty()) report("dynamic services: ${dynamic.joinToString()}")
        return issues
    }
}
