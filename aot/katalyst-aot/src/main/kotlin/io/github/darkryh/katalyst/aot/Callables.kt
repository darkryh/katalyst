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
)

internal class Callables(private val files: ClassFiles) {
    private val metadata = mutableMapOf<String, KotlinClassMetadata?>()

    private fun metadata(owner: ClassNode): KotlinClassMetadata? =
        metadata.getOrPut(owner.name) { KotlinFacts.readMetadata(owner) }

    fun constructor(owner: ClassNode): ConstructorFacts? {
        val kotlin = (metadata(owner) as? KotlinClassMetadata.Class)?.kmClass
        val methods = owner.methods.filter { it.name == "<init>" }
        if (kotlin == null) {
            val constructor = methods.filterNot { it.access and Opcodes.ACC_SYNTHETIC != 0 }
                .minByOrNull { Type.getArgumentTypes(it.desc).size } ?: return null
            val dependencies = Type.getArgumentTypes(constructor.desc).mapIndexed { index, type ->
                PlanDependency(type.boxedName(), constructor.parameters?.getOrNull(index)?.name, constructor.qualifier(index),
                    optional = false, nullable = false, open = true)
            }
            return ConstructorFacts(constructor.desc, dependencies, "Java constructor")
        }

        val constructor = kotlin.constructors.firstOrNull { !it.isSecondary } ?: kotlin.constructors.minByOrNull { candidate ->
            candidate.valueParameters.count { !it.declaresDefaultValue }
        } ?: return null
        val descriptor = requireNotNull(constructor.signature) { "Missing JVM signature for ${owner.name}" }.descriptor
        val method = methods.singleOrNull { it.desc == descriptor }
        val arguments = Type.getArgumentTypes(descriptor)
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
        val target = if (optional) methods.singleOrNull { it.desc == defaultsDescriptor } else method
        val ownerPackage = owner.name.substringBeforeLast('/', "")
        val helper = !owner.isPublic() || target != null && target.access and Opcodes.ACC_PUBLIC == 0
        val fallback = when {
            method == null || target == null && !optional || target != null && target.access and Opcodes.ACC_PRIVATE != 0 ->
                "JVM access"
            dependencies.any { !accessible(it.type, if (helper) ownerPackage else null) } -> "JVM access"
            method.access and Opcodes.ACC_SYNTHETIC != 0 -> "synthetic JVM constructor"
            kotlin.isInner -> "inner class receiver"
            arguments.size != dependencies.size ||
                arguments.zip(dependencies).any { (argument, dependency) -> argument.boxedName() != dependency.type } ->
                "Kotlin/JVM parameter adaptation"
            target == null -> "Kotlin defaults"
            else -> null
        }
        return ConstructorFacts(descriptor, dependencies, fallback, defaultsDescriptor, helper)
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
