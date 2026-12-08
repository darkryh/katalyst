package io.github.darkryh.katalyst.scheduler.aot

import io.github.darkryh.katalyst.aot.spi.AotContext
import io.github.darkryh.katalyst.aot.spi.AotContribution
import io.github.darkryh.katalyst.aot.spi.AotContributor
import io.github.darkryh.katalyst.aot.spi.KotlinFacts
import io.github.darkryh.katalyst.aot.spi.binaryName
import io.github.darkryh.katalyst.aot.spi.boxedName
import io.github.darkryh.katalyst.aot.spi.internalName
import io.github.darkryh.katalyst.discovery.model.PlanDependency
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.SchedulerBytecode
import io.github.darkryh.katalyst.discovery.model.SchedulerSection
import io.github.darkryh.katalyst.discovery.model.SchedulerSection.SchedulerMethod
import io.github.darkryh.katalyst.discovery.model.SchedulerSection.SchedulerService
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode
import kotlin.metadata.KmClass
import kotlin.metadata.KmClassifier
import kotlin.metadata.KmFunction
import kotlin.metadata.KmType
import kotlin.metadata.KmTypeParameter
import kotlin.metadata.Visibility
import kotlin.metadata.declaresDefaultValue
import kotlin.metadata.isNullable
import kotlin.metadata.isSuspend
import kotlin.metadata.jvm.signature
import kotlin.metadata.visibility
import kotlin.metadata.jvm.getterSignature
import kotlin.metadata.jvm.setterSignature

private const val HANDLE = "io.github.darkryh.katalyst.scheduler.job.SchedulerJobHandle"

/**
 * Computes, at build time, what `SchedulerInitializer` computes with kotlin-reflect and ASM at boot: for every
 * discovered service, the member functions that return a `SchedulerJobHandle` (public and private), the verdict of the
 * bytecode proof for each public one with the methods it visited, and a direct call site for the ones that can be
 * invoked without reflection. The runtime keeps the instance-level decisions (which services exist, what an accepted
 * method's helpers suppress) and its dynamic path for any class outside this section.
 */
class SchedulerAotContributor : AotContributor {
    override val id: String = SchedulerSection.ID

    override fun contribute(context: AotContext): AotContribution? {
        val services = context.categories["services"].orEmpty()
        if (services.isEmpty()) return null
        val analysis = Analysis(context)
        val emitted = SchedulerSites()
        val planned = services.mapNotNull { analysis.service(it, emitted) }
        val classes = emitted.finish()
        val section = SchedulerSection(if (emitted.isEmpty()) null else SchedulerSites.CLASS.binaryName(), planned)
        return AotContribution(section.encode(), classes)
    }

    private class Analysis(private val context: AotContext) {
        private val facts = HashMap<String, SchedulerBytecode.ClassFacts?>()

        private fun classFacts(owner: String): SchedulerBytecode.ClassFacts? = facts.getOrPut(owner) {
            context.classBytes(owner.binaryName())?.let(SchedulerBytecode::parse)
        }

        /** The service's plan record, or null when something about its hierarchy cannot be decided from class files. */
        fun service(name: String, sites: SchedulerSites): SchedulerService? {
            val node = context.classNode(name) ?: return null
            val kotlin = context.kotlinClass(name) ?: return null
            val chain = enumerate(node) ?: return null
            val candidates = mutableListOf<Candidate>()
            val seen = hashSetOf<Pair<String, String>>()
            for (owner in chain) {
                val ownerKotlin = context.kotlinClass(owner.name.binaryName())
                val functions = ownerKotlin?.functions.orEmpty().associateBy { it.signature?.let { s -> s.name to s.descriptor } }
                val accessors = ownerKotlin?.properties.orEmpty().flatMapTo(hashSetOf()) { property ->
                    listOfNotNull(property.getterSignature, property.setterSignature).map { it.name to it.descriptor }
                }
                for (method in owner.methods) {
                    if (method.name.startsWith("<") || method.access and Opcodes.ACC_STATIC != 0) continue
                    val key = method.name to method.desc
                    if (method.access and Opcodes.ACC_BRIDGE != 0) {
                        seen += key
                        continue
                    }
                    if (method.access and Opcodes.ACC_SYNTHETIC != 0) continue
                    if (!seen.add(key)) continue
                    val function = functions[key]
                    if (function == null) {
                        if (key in accessors) continue
                        // A JVM member kotlin-reflect would report but the metadata does not describe: only a problem
                        // when it could register jobs.
                        if (ownerKotlin == null && owner.name.startsWith("java/")) continue
                        if (couldRegisterJobs(method)) return null
                        continue
                    }
                    val handle = returnsHandle(function, ownerKotlin!!) ?: return null
                    if (!handle) continue
                    if (function.receiverParameterType != null) return null
                    val private = function.visibility == Visibility.PRIVATE || function.visibility == Visibility.PRIVATE_TO_THIS
                    // Private members of a supertype are not inherited members.
                    if (private && owner !== node) continue
                    candidates += Candidate(owner, ownerKotlin, method, function, private)
                }
            }
            val hierarchy = hierarchyOf(node)
            val simple = kotlin.name.substringAfterLast('/').substringAfterLast('.')
            val methods = candidates.sortedWith(compareBy({ it.function.name }, { it.method.desc })).map { candidate ->
                val ref = SchedulerBytecode.MethodRef(candidate.owner.name, candidate.method.name, candidate.method.desc)
                if (candidate.private) {
                    SchedulerMethod(candidate.function.name, ref, true, false, emptyList(), PlanFormat.NO_CALL_SITE)
                } else {
                    val outcome = try {
                        SchedulerBytecode.validate(ref, hierarchy + hierarchyOf(candidate.owner), ::classFacts)
                    } catch (_: Exception) {
                        SchedulerBytecode.Outcome(false, emptySet())
                    }
                    val direct = if (outcome.valid) directSite(node, simple, candidate, sites) else null
                    SchedulerMethod(
                        candidate.function.name, ref, false, outcome.valid, outcome.visited.toList(),
                        direct?.site ?: PlanFormat.NO_CALL_SITE, candidate.function.isSuspend,
                        direct?.parameters.orEmpty().map { SchedulerSection.Parameter(it.type, it.name, it.qualifier, it.nullable) },
                    )
                }
            }
            return SchedulerService(name, kotlin.name.replace('/', '.'), simple, methods)
        }

        private class Candidate(
            val owner: ClassNode, val ownerKotlin: KmClass, val method: MethodNode, val function: KmFunction, val private: Boolean,
        )

        /** The service class followed by its superclasses and then every interface, nearest first; null when a class is unknown. */
        private fun enumerate(node: ClassNode): List<ClassNode>? {
            val result = linkedMapOf<String, ClassNode>()
            val pending = ArrayDeque<ClassNode>()
            val interfaces = ArrayDeque<String>()
            var current: ClassNode? = node
            while (current != null && current.name != "java/lang/Object") {
                if (result.putIfAbsent(current.name, current) != null) break
                interfaces.addAll(current.interfaces)
                val parent = current.superName
                current = if (parent == null || parent == "java/lang/Object") null else context.classNode(parent.binaryName()) ?: return null
            }
            while (interfaces.isNotEmpty()) {
                val name = interfaces.removeFirst()
                if (name in result) continue
                if (name.startsWith("java/") || name.startsWith("kotlin/")) continue
                val iface = context.classNode(name.binaryName()) ?: return null
                result[name] = iface
                interfaces.addAll(iface.interfaces)
            }
            for (owner in result.values) {
                // A non-JDK Java class cannot be described by Kotlin metadata, so the plan leaves it to the runtime.
                if (context.kotlinClass(owner.name.binaryName()) == null && !owner.name.startsWith("java/")) return null
            }
            return result.values.toList()
        }

        /** Internal names of the class, its superclasses and every interface (plus Kotlin `DefaultImpls`), like the runtime. */
        private fun hierarchyOf(node: ClassNode): Set<String> {
            val names = linkedSetOf<String>()
            fun interfaces(name: String) {
                if (!names.add(name)) return
                names += "$name\$DefaultImpls"
                context.classNode(name.binaryName())?.interfaces?.forEach(::interfaces)
            }
            var current: ClassNode? = node
            while (current != null && current.name != "java/lang/Object") {
                names += current.name
                current.interfaces.forEach(::interfaces)
                current = current.superName?.let { context.classNode(it.binaryName()) }
            }
            return names
        }

        /** Null when the return type cannot be decided; otherwise whether it erases to a `SchedulerJobHandle` (or subtype). */
        private fun returnsHandle(function: KmFunction, owner: KmClass): Boolean? {
            val name = erasure(function.returnType, function.typeParameters + owner.typeParameters, 0) ?: return null
            return name == HANDLE || HANDLE in context.ancestors(name)
        }

        private fun erasure(type: KmType, parameters: List<KmTypeParameter>, depth: Int): String? {
            if (depth > 8) return null
            return when (val classifier = type.classifier) {
                is KmClassifier.Class -> classifier.name.replace('.', '$').binaryName()
                is KmClassifier.TypeParameter -> {
                    val bound = parameters.firstOrNull { it.id == classifier.id }?.upperBounds?.firstOrNull()
                        ?: return "java.lang.Object"
                    erasure(bound, parameters, depth + 1)
                }
                is KmClassifier.TypeAlias -> null
            }
        }

        private fun couldRegisterJobs(method: MethodNode): Boolean {
            val returned = Type.getReturnType(method.desc)
            if (returned.sort == Type.OBJECT && (returned.className == HANDLE || HANDLE in context.ancestors(returned.className))) return true
            if (method.name.contains('-')) return true
            val last = Type.getArgumentTypes(method.desc).lastOrNull()
            return last?.className == "kotlin.coroutines.Continuation"
        }

        /** A call site when the method can be invoked without reflection, else null. */
        private class Direct(val site: Int, val parameters: List<PlanDependency>)

        private fun directSite(service: ClassNode, simpleName: String, candidate: Candidate, sites: SchedulerSites): Direct? {
            val method = candidate.method
            val function = candidate.function
            if (service.access and Opcodes.ACC_PUBLIC == 0 || method.access and Opcodes.ACC_PUBLIC == 0) return null
            if (function.valueParameters.any { it.declaresDefaultValue }) return null
            val arguments = Type.getArgumentTypes(method.desc)
            val suspend = function.isSuspend
            val value = if (suspend) arguments.dropLast(1) else arguments.toList()
            if (value.size != function.valueParameters.size) return null
            val typeParameters = function.typeParameters + candidate.ownerKotlin.typeParameters
            val dependencies = function.valueParameters.mapIndexed { index, parameter ->
                val type = KotlinFacts.erasedType(parameter.type, typeParameters, value[index]) { context.classNode(it) }
                if (type != value[index].boxedName()) return null
                if (!accessible(type)) return null
                PlanDependency(type, parameter.name, KotlinFacts.qualifier(method, index), false, parameter.type.isNullable, true)
            }
            val description = "scheduler method $simpleName.${function.name}()"
            return Direct(sites.add(service.name, method.name, method.desc, suspend, dependencies, description), dependencies)
        }

        private fun accessible(type: String): Boolean {
            val element = if (type.startsWith("[")) {
                val component = Type.getType(type.internalName()).elementType
                if (component.sort != Type.OBJECT) return true
                component.className
            } else type
            val node = context.classNode(element) ?: return true
            return node.access and Opcodes.ACC_PUBLIC != 0
        }
    }
}
