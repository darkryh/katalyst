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
import kotlin.metadata.jvm.signature
import kotlin.metadata.visibility
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode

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
        for (node in listOf(owner) + files.ancestors(owner.name.binaryName()).mapNotNull(files::facts)) {
            val kotlin = (metadata(node) as? KotlinClassMetadata.Class)?.kmClass ?: continue
            for (property in kotlin.properties) {
                if (node != owner && property.visibility in setOf(Visibility.PRIVATE, Visibility.PRIVATE_TO_THIS)) continue
                if (property.name in properties) continue
                val type = erasedType(property.returnType, kotlin.typeParameters, null)
                properties[property.name] = if (property.isVar && type in names) {
                    PlanDependency(type, property.name, null, optional = true, nullable = property.returnType.isNullable,
                        open = true, property = true)
                } else null
            }
        }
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
