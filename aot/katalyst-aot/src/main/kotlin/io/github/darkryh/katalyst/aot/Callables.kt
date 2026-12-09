package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.aot.spi.KotlinFacts
import io.github.darkryh.katalyst.aot.spi.boxedName
import io.github.darkryh.katalyst.discovery.model.PlanDependency
import kotlin.metadata.KmClass
import kotlin.metadata.KmClassifier
import kotlin.metadata.KmType
import kotlin.metadata.KmTypeParameter
import kotlin.metadata.Visibility
import kotlin.metadata.declaresDefaultValue
import kotlin.metadata.isInner
import kotlin.metadata.isValue
import kotlin.metadata.isNullable
import kotlin.metadata.isSecondary
import kotlin.metadata.isVar
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.jvm.fieldSignature
import kotlin.metadata.jvm.getterSignature
import kotlin.metadata.jvm.setterSignature
import kotlin.metadata.jvm.signature
import kotlin.metadata.visibility
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

private const val DEFAULT_MARKER = "Lkotlin/jvm/internal/DefaultConstructorMarker;"

internal const val TRANSACTIONS = "io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager"
internal const val SCHEDULER = "io.github.darkryh.katalyst.scheduler.service.SchedulerService"

internal data class ConstructorFacts(
    val descriptor: String,
    val dependencies: List<PlanDependency>,
    val fallback: String?,
    /** Descriptor of Kotlin's synthetic defaults constructor when any parameter has a default; null otherwise. */
    val defaultsDescriptor: String? = null,
    /** The call site must live in the owner's package (non-public class, or a package-private constructor). */
    val helper: Boolean = false,
    /** Descriptor of the public synthetic accessor that reaches a private constructor (takes a null `DefaultConstructorMarker`). */
    val accessorDescriptor: String? = null,
    /** Parameter indexes that arrive as a value class instance and are passed unboxed (`unbox-impl`). */
    val unboxed: Set<Int> = emptySet(),
)

internal class Callables(private val files: ClassFiles) {
    private val metadata = mutableMapOf<String, KotlinClassMetadata?>()
    private val exactRoutes = mutableListOf<ExactRoute>()
    private val propertyAccess = linkedMapOf<String, List<PropertyAccess>>()

    private fun metadata(owner: ClassNode): KotlinClassMetadata? =
        metadata.getOrPut(owner.name) { KotlinFacts.readMetadata(owner) }

    fun constructor(owner: ClassNode): ConstructorFacts? {
        val kotlin = (metadata(owner) as? KotlinClassMetadata.Class)?.kmClass
        val methods = owner.methods.filter { it.name == "<init>" }
        if (kotlin == null) return javaConstructor(owner, methods)

        val constructor = kotlin.constructors.firstOrNull { !it.isSecondary } ?: kotlin.constructors.minByOrNull { candidate ->
            candidate.valueParameters.count { !it.declaresDefaultValue }
        } ?: return null
        val descriptor = requireNotNull(constructor.signature) { "Missing JVM signature for ${owner.name}" }.descriptor
        val method = methods.singleOrNull { it.desc == descriptor }
        // A constructor with value-class parameters is described by its public synthetic accessor form
        // `(..., DefaultConstructorMarker)`; the parameters are the ones before the marker.
        val accessorForm = method != null && method.access and Opcodes.ACC_SYNTHETIC != 0 &&
            method.access and Opcodes.ACC_PUBLIC != 0 && descriptor.endsWith(DEFAULT_MARKER + ")V") &&
            !descriptor.contains("I$DEFAULT_MARKER")
        val arguments = Type.getArgumentTypes(descriptor).let { if (accessorForm) it.dropLast(1).toTypedArray() else it }
        val receiverOffset = if (kotlin.isInner || owner.access and Opcodes.ACC_ENUM != 0) {
            if (kotlin.isInner) 1 else 2
        } else 0
        val dependencies = constructor.valueParameters.mapIndexed { index, parameter ->
            val argument = arguments.getOrNull(index + receiverOffset)
            val target = erasedType(parameter.type, kotlin.typeParameters, argument)
            PlanDependency(target, parameter.name, method?.qualifier(index + receiverOffset), parameter.declaresDefaultValue,
                parameter.type.isNullable, open = true)
        }
        val optional = dependencies.any { it.optional }
        val defaultsDescriptor = if (optional) {
            descriptor.removeSuffix(")V") + "I".repeat((dependencies.size + 31) / 32) + DEFAULT_MARKER + ")V"
        } else null
        // A private constructor is reachable (legally, without reflection) through the public synthetic accessor the
        // Kotlin compiler emits when the class itself, a companion or a nested class calls it.
        val accessorDescriptor = when {
            optional -> null
            accessorForm -> descriptor
            method != null && method.access and Opcodes.ACC_PRIVATE != 0 -> descriptor.removeSuffix(")V") + DEFAULT_MARKER + ")V"
            else -> null
        }
        val accessor = accessorDescriptor?.let { wanted ->
            methods.singleOrNull { it.desc == wanted && it.access and Opcodes.ACC_PUBLIC != 0 && it.access and Opcodes.ACC_SYNTHETIC != 0 }
        }
        val target = when {
            optional -> methods.singleOrNull { it.desc == defaultsDescriptor }
            else -> accessor ?: method
        }
        val ownerPackage = owner.name.substringBeforeLast('/', "")
        val helper = !owner.isPublic() || target != null && target.access and Opcodes.ACC_PUBLIC == 0
        // Parameters whose JVM type differs from the requested type: only an unboxable value class is understood.
        val adapted = arguments.zip(dependencies).withIndex().filter { (_, pair) ->
            pair.first.boxedName() != pair.second.type
        }
        val unboxed = adapted.filter { (index, pair) ->
            val dependency = pair.second
            !dependency.optional && !dependency.nullable && !dependency.type.startsWith("[") &&
                isUnboxable(dependency.type, pair.first) && arguments.size == dependencies.size && index >= 0
        }.map { it.index }.toSet()
        val fallback = when {
            method == null || target == null && !optional || target != null && target.access and Opcodes.ACC_PRIVATE != 0 ->
                "JVM access"
            dependencies.any { !accessible(it.type, if (helper) ownerPackage else null) } -> "JVM access"
            method.access and Opcodes.ACC_SYNTHETIC != 0 && accessor == null -> "synthetic JVM constructor"
            kotlin.isInner -> "inner class receiver"
            arguments.size != dependencies.size || adapted.size != unboxed.size -> "Kotlin/JVM parameter adaptation"
            target == null -> "Kotlin defaults"
            else -> null
        }
        return ConstructorFacts(descriptor, dependencies, fallback, defaultsDescriptor, helper,
            accessor?.let { accessorDescriptor }, unboxed)
    }

    /** Classifies a selected plan constructor and rejects shapes the legacy invoker cannot supply. */
    fun constructorForPlan(owner: ClassNode): ConstructorFacts? {
        val facts = constructor(owner) ?: return null
        val kotlin = (metadata(owner) as? KotlinClassMetadata.Class)?.kmClass
        val signature = Type.getMethodType(facts.descriptor)
        val arguments = signature.argumentTypes.toList()
        val valueClass = kotlin?.isValue == true
        val javaInner = kotlin == null && owner.innerClasses.any { it.name == owner.name && it.access and Opcodes.ACC_STATIC == 0 }
        val marker = arguments.lastOrNull()?.descriptor == DEFAULT_MARKER && arguments.size == facts.dependencies.size + 1
        val parameters = if (marker) arguments.dropLast(1) else arguments
        val unsupported = when {
            kotlin?.isInner == true || javaInner -> "inner class requires an outer receiver"
            owner.access and Opcodes.ACC_ENUM != 0 -> "enum constructors cannot be invoked"
            facts.fallback == "Java constructor ambiguity" -> "multiple Java constructors have the same minimum arity"
            parameters.size != facts.dependencies.size -> "constructor parameter layout cannot be supplied"
            parameters.zip(facts.dependencies).any { (jvm, request) ->
                jvm.boxedName() != request.type && !isUnboxable(request.type, jvm)
            } -> "Kotlin/JVM parameter adaptation cannot be supplied"
            else -> null
        }
        if (unsupported != null) rejected(owner, "<init>", facts.descriptor, unsupported)

        val name = if (valueClass) "constructor-impl" else "<init>"
        requireMember(owner, name, facts.descriptor)
        if (facts.dependencies.any { it.optional }) {
            val suffix = if (valueClass) "Ljava/lang/Object;" else DEFAULT_MARKER
            val defaults = "(" + parameters.joinToString("") { it.descriptor } +
                "I".repeat((parameters.size + 31) / 32) + suffix + ")" + signature.returnType.descriptor
            requireMember(owner, if (valueClass) "constructor-impl\$default" else name, defaults)
        }
        return if (valueClass || marker && facts.dependencies.any { it.optional }) {
            facts.copy(fallback = "exact JVM constructor")
        } else {
            facts
        }
    }

    /** Records argument and default-mask facts for a route that needs JVM member access. */
    fun recordExactRoute(owner: ClassNode, method: MethodNode) {
        val signature = Type.getMethodType(method.desc)
        val arguments = signature.argumentTypes
        val functions = when (val file = metadata(owner)) {
            is KotlinClassMetadata.FileFacade -> file.kmPackage.functions
            is KotlinClassMetadata.MultiFileClassPart -> file.kmPackage.functions
            is KotlinClassMetadata.MultiFileClassFacade -> file.partClassNames.flatMap { name ->
                (files.facts(name.binaryName())?.let(::metadata) as? KotlinClassMetadata.MultiFileClassPart)
                    ?.kmPackage?.functions.orEmpty()
            }
            else -> emptyList()
        }
        val function = functions.singleOrNull { it.signature?.name == method.name && it.signature?.descriptor == method.desc }
        val offset = if (function?.receiverParameterType != null) 0 else 1
        val parameters = function?.valueParameters?.drop(offset).orEmpty()
        if (arguments.size != parameters.size + 1) {
            rejected(owner, method.name, method.desc, "legacy route invocation cannot supply this receiver or parameter layout")
        }
        val dependencies = parameters.mapIndexed { index, parameter ->
            val jvm = arguments[index + 1]
            val target = erasedType(parameter.type, function!!.typeParameters, jvm)
            if (jvm.boxedName() != target && !isUnboxable(target, jvm)) {
                rejected(owner, method.name, method.desc, "Kotlin/JVM adaptation for ${parameter.name} cannot be supplied")
            }
            PlanDependency(target, parameter.name, method.qualifier(index + 1), parameter.declaresDefaultValue,
                parameter.type.isNullable, open = true)
        }
        val defaults = if (dependencies.any { it.optional }) {
            method.desc.substringBefore(')') + "I".repeat((parameters.size + offset + 31) / 32) +
                "Ljava/lang/Object;)" + signature.returnType.descriptor
        } else null
        if (defaults != null) requireMember(owner, "${method.name}\$default", defaults)
        exactRoutes += ExactRoute(owner.name.binaryName(), method.name, method.desc, defaults, offset, dependencies)
    }

    /** Serializes JVM property accessors and exact route members independently of discovery facts. */
    fun linkedMembers(): Map<String, ByteArray> {
        if (exactRoutes.isEmpty() && propertyAccess.isEmpty()) return emptyMap()
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(1)
            out.writeInt(exactRoutes.size)
            exactRoutes.forEach { route ->
                out.writeUTF(route.owner)
                out.writeUTF(route.name)
                out.writeUTF(route.descriptor)
                out.writeOptionalUTF(route.defaults)
                out.writeByte(route.maskOffset)
                out.writeInt(route.parameters.size)
                route.parameters.forEach {
                    out.writeUTF(it.type)
                    out.writeOptionalUTF(it.name)
                    out.writeOptionalUTF(it.qualifier)
                    out.writeBoolean(it.optional)
                    out.writeBoolean(it.nullable)
                }
            }
            out.writeInt(propertyAccess.size)
            propertyAccess.forEach { (name, properties) ->
                out.writeUTF(name)
                out.writeInt(properties.size)
                properties.forEach {
                    out.writeUTF(it.name)
                    out.writeUTF(it.owner)
                    out.writeUTF(it.type)
                    out.writeOptionalUTF(it.getter)
                    out.writeOptionalUTF(it.setter)
                    out.writeOptionalUTF(it.field)
                }
            }
        }
        return mapOf("di-members" to bytes.toByteArray())
    }

    private fun DataOutputStream.writeOptionalUTF(value: String?) {
        writeBoolean(value != null)
        if (value != null) writeUTF(value)
    }

    private fun requireMember(owner: ClassNode, name: String, descriptor: String) {
        if (owner.methods.none { it.name == name && it.desc == descriptor }) {
            rejected(owner, name, descriptor, "exact JVM member is missing")
        }
    }

    private fun rejected(owner: ClassNode, name: String, descriptor: String, reason: String): Nothing =
        error("Unsupported Katalyst invocation ${owner.name.binaryName()}.$name$descriptor: $reason")

    private class ExactRoute(
        val owner: String,
        val name: String,
        val descriptor: String,
        val defaults: String?,
        val maskOffset: Int,
        val parameters: List<PlanDependency>,
    )

    private class PropertyAccess(
        val name: String,
        val owner: String,
        val type: String,
        val getter: String?,
        val setter: String?,
        val field: String?,
    )

    /** A Kotlin value class whose `unbox-impl` returns exactly the JVM parameter type. */
    private fun isUnboxable(type: String, argument: Type): Boolean {
        val node = files.facts(type) ?: return false
        if (!(metadata(node) as? KotlinClassMetadata.Class)?.kmClass.let { it != null && it.isValue }) return false
        return node.methods.any { it.name == "unbox-impl" && it.desc == "()" + argument.descriptor && it.access and Opcodes.ACC_PUBLIC != 0 }
    }

    /**
     * A Java class: kotlin-reflect picks the constructor with the fewest parameters (declaration order breaks ties, which
     * the JVM does not guarantee, so a tie stays reflective), names unnamed parameters `argN` and never treats a platform
     * type as nullable. Anything that would need the outer instance, a private constructor or an array stays reflective.
     */
    private fun javaConstructor(owner: ClassNode, methods: List<MethodNode>): ConstructorFacts? {
        val candidates = methods.filterNot { it.access and Opcodes.ACC_SYNTHETIC != 0 }
        val constructor = candidates.minByOrNull { Type.getArgumentTypes(it.desc).size } ?: return null
        val arguments = Type.getArgumentTypes(constructor.desc)
        val dependencies = arguments.mapIndexed { index, type ->
            PlanDependency(type.boxedName(), constructor.parameters?.getOrNull(index)?.name ?: "arg$index",
                constructor.qualifier(index), optional = false, nullable = false, open = true)
        }
        val ownerPackage = owner.name.substringBeforeLast('/', "")
        val helper = !owner.isPublic() || constructor.access and Opcodes.ACC_PUBLIC == 0
        val nested = owner.innerClasses.firstOrNull { it.name == owner.name }
        val fallback = when {
            candidates.count { Type.getArgumentTypes(it.desc).size == arguments.size } > 1 -> "Java constructor ambiguity"
            owner.access and Opcodes.ACC_ENUM != 0 -> "Java enum"
            nested != null && nested.access and Opcodes.ACC_STATIC == 0 -> "inner class receiver"
            constructor.access and Opcodes.ACC_PRIVATE != 0 -> "JVM access"
            arguments.any { it.sort == Type.ARRAY } -> "Java array parameter"
            dependencies.any { !accessible(it.type, if (helper) ownerPackage else null) } -> "JVM access"
            else -> null
        }
        return ConstructorFacts(constructor.desc, dependencies, fallback, helper = helper)
    }

    /** Whether [type] can be named from generated code in [packageName] (null: from the generated package). */
    private fun accessible(type: String, packageName: String?): Boolean {
        val element = if (type.startsWith("[")) {
            val component = Type.getType(type.internalName()).elementType
            if (component.sort != Type.OBJECT) return true
            component.className
        } else type
        val node = files.facts(element) ?: return true
        return node.access and Opcodes.ACC_PUBLIC != 0 || packageName != null && node.name.substringBeforeLast('/', "") == packageName
    }

    /**
     * Superset of the runtime pre-filter (`mayDeclareWellKnownProperty`): true when the class or any ancestor has
     * a non-static field, or a one-argument method, typed as a well-known injectable service. Unknown ancestors
     * keep the runtime path.
     */
    fun mayInjectProperties(owner: ClassNode): Boolean {
        val names = setOf(TRANSACTIONS, SCHEDULER)
        for (node in listOf(owner) + files.ancestors(owner.name.binaryName()).map { files.facts(it) ?: return true }) {
            if (node.fields.any { it.access and Opcodes.ACC_STATIC == 0 && Type.getType(it.desc).className in names }) return true
            if (node.methods.any { !it.name.startsWith("<") &&
                    Type.getArgumentTypes(it.desc).singleOrNull()?.className in names }) return true
        }
        return false
    }

    fun wellKnownProperties(owner: ClassNode): List<PlanDependency> {
        val names = setOf(TRANSACTIONS, SCHEDULER)
        val properties = linkedMapOf<String, PlanDependency?>()
        val access = mutableListOf<PropertyAccess>()
        for (node in listOf(owner) + files.ancestors(owner.name.binaryName()).mapNotNull(files::facts)) {
            val kotlin = (metadata(node) as? KotlinClassMetadata.Class)?.kmClass ?: continue
            for (property in kotlin.properties) {
                if (node != owner && property.visibility in setOf(Visibility.PRIVATE, Visibility.PRIVATE_TO_THIS)) continue
                if (property.name in properties) continue
                val type = erasedType(property.returnType, kotlin.typeParameters, null)
                properties[property.name] = if (property.isVar && type in names) {
                    val getter = property.getterSignature?.name
                    val setter = property.setterSignature?.name
                    val field = property.fieldSignature?.name
                    if (property.returnType.classifier is KmClassifier.Class &&
                        (getter != null || field != null) && (setter != null || field != null)
                    ) {
                        access += PropertyAccess(property.name, node.name.binaryName(), type, getter, setter, field)
                    }
                    PlanDependency(type, property.name, null, optional = true, nullable = property.returnType.isNullable,
                        open = true, property = true)
                } else null
            }
        }
        if (access.isNotEmpty()) propertyAccess[owner.name.binaryName()] = access.sortedBy { it.name }
        return properties.values.filterNotNull().sortedBy { it.name }
    }

    fun isSimpleRoute(owner: ClassNode, method: MethodNode): Boolean {
        if (!owner.isPublic() || method.access and Opcodes.ACC_PUBLIC == 0 || Type.getArgumentTypes(method.desc).size != 1) {
            return false
        }
        val functions = when (val file = metadata(owner)) {
            is KotlinClassMetadata.FileFacade -> file.kmPackage.functions
            is KotlinClassMetadata.MultiFileClassPart -> file.kmPackage.functions
            else -> return false
        }
        return functions.any {
            it.signature?.name == method.name && it.signature?.descriptor == method.desc &&
                it.receiverParameterType != null && it.valueParameters.isEmpty()
        }
    }

    private fun erasedType(type: KmType, parameters: List<KmTypeParameter>, argument: Type?): String =
        KotlinFacts.erasedType(type, parameters, argument, files::facts)

    private fun MethodNode.qualifier(index: Int): String? = KotlinFacts.qualifier(this, index)
}

internal fun ClassNode.isPublic(): Boolean = access and Opcodes.ACC_PUBLIC != 0
