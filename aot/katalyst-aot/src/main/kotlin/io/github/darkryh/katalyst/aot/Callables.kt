package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.aot.spi.KotlinFacts
import io.github.darkryh.katalyst.aot.spi.boxedName
import io.github.darkryh.katalyst.discovery.model.PlanDependency
import io.github.darkryh.katalyst.discovery.model.PlanFormat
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
    /** The call site must live in the owner's package (non-public class, constructor or parameter type). */
    val helper: Boolean = false,
    /** Descriptor of the public synthetic accessor that reaches a private constructor (takes a null `DefaultConstructorMarker`). */
    val accessorDescriptor: String? = null,
)

/** Where generated code can use a JVM member from. */
private enum class Reach { PUBLIC, PACKAGE, PRIVATE }

internal class Callables(private val files: ClassFiles) {
    private val metadata = mutableMapOf<String, KotlinClassMetadata?>()
    private val exactRoutes = mutableListOf<ExactRoute>()
    private val propertyAccess = linkedMapOf<String, List<PropertyAccess>>()

    private fun metadata(owner: ClassNode): KotlinClassMetadata? =
        metadata.getOrPut(owner.name) { KotlinFacts.readMetadata(owner) }

    fun constructor(owner: ClassNode): ConstructorFacts? {
        val kotlin = (metadata(owner) as? KotlinClassMetadata.Class)?.kmClass
        val name = if (kotlin?.isValue == true) "constructor-impl" else "<init>"
        val methods = owner.methods.filter { it.name == name }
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
            arguments.joinToString("", "(") { it.descriptor } + "I".repeat((dependencies.size + 31) / 32) +
                DEFAULT_MARKER + ")" + Type.getReturnType(descriptor).descriptor
        } else null
        // A private constructor is reachable (legally, without reflection) through the public synthetic accessor the
        // Kotlin compiler emits when the class itself, a companion or a nested class calls it.
        val accessorDescriptor = when {
            optional -> null
            accessorForm -> descriptor
            method != null && !kotlin.isValue && method.access and Opcodes.ACC_PRIVATE != 0 -> descriptor.removeSuffix(")V") + DEFAULT_MARKER + ")V"
            else -> null
        }
        val accessor = accessorDescriptor?.let { wanted ->
            methods.singleOrNull { it.desc == wanted && it.access and Opcodes.ACC_PUBLIC != 0 && it.access and Opcodes.ACC_SYNTHETIC != 0 }
        }
        // The default bridge of a private constructor is package-private.
        val target = if (optional) {
            owner.methods.singleOrNull { it.name == (if (kotlin.isValue) "$name\$default" else name) && it.desc == defaultsDescriptor }
        } else accessor ?: method
        val reach = if (method == null || target == null) Reach.PRIVATE else reach(owner, target.access, arguments.toList())
        // A parameter whose JVM type differs from the requested type is understood only as an unboxed value class.
        val fallback = when {
            reach == Reach.PRIVATE -> "JVM access"
            kotlin.isInner -> "inner class receiver"
            arguments.size != dependencies.size || arguments.zip(dependencies).any { (jvm, request) ->
                jvm.boxedName() != request.type && !isUnboxable(request.type, jvm)
            } -> "Kotlin/JVM parameter adaptation"
            else -> null
        }
        return ConstructorFacts(descriptor, dependencies, fallback, defaultsDescriptor, reach == Reach.PACKAGE,
            accessor?.let { accessorDescriptor })
    }

    private fun reach(owner: ClassNode, access: Int, named: List<Type> = emptyList()): Reach {
        val types = named.mapNotNull { files.facts((if (it.sort == Type.ARRAY) it.elementType else it).className) }
        val location = owner.name.substringBeforeLast('/', "")
        return when {
            access and Opcodes.ACC_PRIVATE != 0 -> Reach.PRIVATE
            owner.isPublic() && access and Opcodes.ACC_PUBLIC != 0 && types.all { it.isPublic() } -> Reach.PUBLIC
            types.all { it.isPublic() || it.name.substringBeforeLast('/', "") == location } -> Reach.PACKAGE
            else -> Reach.PRIVATE
        }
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
            requireMember(owner, if (valueClass) "$name\$default" else name, checkNotNull(facts.defaultsDescriptor))
        }
        return facts
    }

    /** The call-site index of a route, or [PlanFormat.NO_CALL_SITE] after recording the exact member to reflect on. */
    fun route(owner: ClassNode, method: MethodNode, emitter: CallSiteEmitter): Int {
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
        // The default bridge of a private function is package-private.
        val target = if (defaults == null) method else owner.methods.single { it.name == "${method.name}\$default" && it.desc == defaults }
        val reach = reach(owner, target.access, arguments.toList())
        if (reach != Reach.PRIVATE) {
            return emitter.route(owner.name, method.name, method.desc, dependencies, defaults, offset, reach == Reach.PACKAGE)
        }
        exactRoutes += ExactRoute(owner.name.binaryName(), method.name, method.desc, defaults, offset, dependencies)
        return PlanFormat.NO_CALL_SITE
    }

    /**
     * The call-site index of a table instance, or [PlanFormat.NO_CALL_SITE] when its field or constructor is private.
     * Only a [schemaTable] may be a companion object, whose instance is a field of the enclosing class.
     */
    fun table(name: String, schemaTable: Boolean, emitter: CallSiteEmitter): Int {
        val node = checkNotNull(files.facts(name))
        var owner = node
        var field = node.fields.firstOrNull { it.name == "INSTANCE" }
        if (field == null && schemaTable) {
            val inner = node.innerClasses.firstOrNull { it.name == node.name && it.outerName != null } ?: return PlanFormat.NO_CALL_SITE
            owner = checkNotNull(files.facts(inner.outerName.binaryName()))
            field = owner.fields.firstOrNull { it.name == inner.innerName && it.desc == "L${node.name};" } ?: return PlanFormat.NO_CALL_SITE
        }
        val access = if (field != null) field.access else
            node.methods.firstOrNull { it.name == "<init>" && it.desc == "()V" }?.access ?: return PlanFormat.NO_CALL_SITE
        if (field != null && (access and Opcodes.ACC_STATIC == 0 || field.desc != "L${node.name};")) return PlanFormat.NO_CALL_SITE
        val reach = reach(owner, access)
        return if (reach == Reach.PRIVATE) PlanFormat.NO_CALL_SITE
            else emitter.table(owner.name, field?.name, node.name, reach == Reach.PACKAGE)
    }

    private fun read(property: PropertyAccess, emitter: CallSiteEmitter): Int = access(property, property.getter, "()L%s;") { owner, helper ->
        emitter.read(owner, property.getter, property.field, property.type.internalName(), helper)
    }

    private fun write(property: PropertyAccess, emitter: CallSiteEmitter): Int = access(property, property.setter, "(L%s;)V") { owner, helper ->
        emitter.write(owner, property.setter, property.field, property.type.internalName(), helper)
    }

    private fun access(property: PropertyAccess, accessor: String?, descriptor: String, emit: (ClassNode, Boolean) -> Int): Int {
        val owner = checkNotNull(files.facts(property.owner))
        val type = property.type.internalName()
        val member = if (accessor == null) owner.fields.firstOrNull { it.name == property.field && it.desc == "L$type;" }?.access
            else owner.methods.firstOrNull { it.name == accessor && it.desc == descriptor.format(type) }?.access
        val reach = if (member == null) Reach.PRIVATE else reach(owner, member, listOf(Type.getObjectType(type)))
        return if (reach == Reach.PRIVATE) PlanFormat.NO_CALL_SITE else emit(owner, reach == Reach.PACKAGE)
    }

    /** Classes the exact members below name at run time, besides the ones every plan lists. */
    fun exactTypes(): List<String> = exactRoutes.flatMap { route -> route.parameters.map { it.type } + route.owner } +
        propertyAccess.values.flatten().flatMap { listOf(it.owner, it.type) }

    /** Serializes property accesses and exact route members independently of discovery facts. */
    fun linkedMembers(emitter: CallSiteEmitter): Map<String, ByteArray> {
        if (exactRoutes.isEmpty() && propertyAccess.isEmpty()) return emptyMap()
        // Components that inherit one property share its sites.
        val sites = hashMapOf<Pair<String, String>, Pair<Int, Int>>()
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(2)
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
                    val (read, write) = sites.getOrPut(it.owner to it.name) { read(it, emitter) to write(it, emitter) }
                    out.writeInt(read)
                    out.writeInt(write)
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
     * the JVM does not guarantee, so a tie is rejected), names unnamed parameters `argN` and never treats a platform
     * type as nullable.
     */
    private fun javaConstructor(owner: ClassNode, methods: List<MethodNode>): ConstructorFacts? {
        val candidates = methods.filterNot { it.access and Opcodes.ACC_SYNTHETIC != 0 }
        val constructor = candidates.minByOrNull { Type.getArgumentTypes(it.desc).size } ?: return null
        val arguments = Type.getArgumentTypes(constructor.desc)
        val dependencies = arguments.mapIndexed { index, type ->
            PlanDependency(type.boxedName(), constructor.parameters?.getOrNull(index)?.name ?: "arg$index",
                constructor.qualifier(index), optional = false, nullable = false, open = true)
        }
        val reach = reach(owner, constructor.access, arguments.toList())
        val nested = owner.innerClasses.firstOrNull { it.name == owner.name }
        val fallback = when {
            candidates.count { Type.getArgumentTypes(it.desc).size == arguments.size } > 1 -> "Java constructor ambiguity"
            owner.access and Opcodes.ACC_ENUM != 0 -> "Java enum"
            nested != null && nested.access and Opcodes.ACC_STATIC == 0 -> "inner class receiver"
            reach == Reach.PRIVATE -> "JVM access"
            else -> null
        }
        return ConstructorFacts(constructor.desc, dependencies, fallback, helper = reach == Reach.PACKAGE)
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

    private fun erasedType(type: KmType, parameters: List<KmTypeParameter>, argument: Type?): String =
        KotlinFacts.erasedType(type, parameters, argument, files::facts)

    private fun MethodNode.qualifier(index: Int): String? = KotlinFacts.qualifier(this, index)
}

internal fun ClassNode.isPublic(): Boolean = access and Opcodes.ACC_PUBLIC != 0
