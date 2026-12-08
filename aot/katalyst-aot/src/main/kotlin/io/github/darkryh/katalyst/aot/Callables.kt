package io.github.darkryh.katalyst.aot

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
        metadata.getOrPut(owner.name) { owner.readMetadata() }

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
        when (val classifier = type.classifier) {
            is KmClassifier.Class -> {
                val name = classifier.name
                kotlinMappings[name] ?: when {
                    name == "kotlin/Array" -> argument?.boxedName() ?: "[Ljava.lang.Object;"
                    name.startsWith("kotlin/Function") -> name.replace("kotlin/", "kotlin/jvm/functions/").binaryName()
                    else -> name.replace('.', '$').binaryName()
                }
            }
            is KmClassifier.TypeParameter -> {
                val bounds = parameters.find { it.id == classifier.id }?.upperBounds.orEmpty()
                val selected = bounds.firstOrNull { bound ->
                    val name = (bound.classifier as? KmClassifier.Class)?.name?.replace('.', '$')?.binaryName()
                    val access = name?.let(files::facts)?.access
                    access != null && access and (Opcodes.ACC_INTERFACE or Opcodes.ACC_ANNOTATION) == 0
                } ?: bounds.firstOrNull()
                if (selected != null && selected.classifier !is KmClassifier.TypeParameter) {
                    erasedType(selected, parameters, argument)
                } else argument?.boxedName() ?: "java.lang.Object"
            }
            is KmClassifier.TypeAlias -> argument?.boxedName() ?: "java.lang.Object"
        }

    private fun MethodNode.qualifier(index: Int): String? =
        visibleParameterAnnotations?.getOrNull(index)?.firstOrNull {
            it.desc == "Lio/github/darkryh/katalyst/di/injection/InjectNamed;"
        }?.values?.getOrNull(1) as? String
}

internal fun ClassNode.isPublic(): Boolean = access and Opcodes.ACC_PUBLIC != 0

private fun ClassNode.readMetadata(): KotlinClassMetadata? {
    val annotation = visibleAnnotations.orEmpty().firstOrNull { it.desc == "Lkotlin/Metadata;" } ?: return null
    val fields = annotation.values.orEmpty().chunked(2).associate { it[0] as String to it[1] }
    return KotlinClassMetadata.readLenient(Metadata(
        kind = fields["k"] as? Int ?: 1,
        metadataVersion = (fields["mv"] as? List<*>)?.map { it as Int }?.toIntArray() ?: intArrayOf(),
        data1 = (fields["d1"] as? List<*>)?.map { it as String }?.toTypedArray() ?: emptyArray(),
        data2 = (fields["d2"] as? List<*>)?.map { it as String }?.toTypedArray() ?: emptyArray(),
        extraString = fields["xs"] as? String ?: "",
        packageName = fields["pn"] as? String ?: "",
        extraInt = fields["xi"] as? Int ?: 0,
    ))
}

internal fun Type.boxedName(): String = when (sort) {
    Type.BOOLEAN -> "java.lang.Boolean"
    Type.CHAR -> "java.lang.Character"
    Type.BYTE -> "java.lang.Byte"
    Type.SHORT -> "java.lang.Short"
    Type.INT -> "java.lang.Integer"
    Type.FLOAT -> "java.lang.Float"
    Type.LONG -> "java.lang.Long"
    Type.DOUBLE -> "java.lang.Double"
    Type.ARRAY -> descriptor.binaryName()
    else -> className
}

private val kotlinMappings = buildMap {
    putAll(mapOf(
        "Any" to "java.lang.Object", "Nothing" to "java.lang.Void", "String" to "java.lang.String",
        "CharSequence" to "java.lang.CharSequence", "Throwable" to "java.lang.Throwable", "Enum" to "java.lang.Enum",
        "Number" to "java.lang.Number", "Comparable" to "java.lang.Comparable",
        "Annotation" to "java.lang.annotation.Annotation",
        "Boolean" to "java.lang.Boolean", "Char" to "java.lang.Character", "Byte" to "java.lang.Byte",
        "Short" to "java.lang.Short", "Int" to "java.lang.Integer", "Float" to "java.lang.Float",
        "Long" to "java.lang.Long", "Double" to "java.lang.Double",
        "BooleanArray" to "[Z", "CharArray" to "[C", "ByteArray" to "[B", "ShortArray" to "[S",
        "IntArray" to "[I", "FloatArray" to "[F", "LongArray" to "[J", "DoubleArray" to "[D",
    ).mapKeys { "kotlin/${it.key}" })
    for (name in listOf("Iterator", "Collection", "List", "Set", "ListIterator", "Map", "Map.Entry")) {
        val target = "java.util." + name.replace('.', '$')
        put("kotlin/collections/$name", target)
        put("kotlin/collections/Mutable$name", target)
    }
    put("kotlin/collections/MutableMap.MutableEntry", "java.util.Map\$Entry")
    put("kotlin/collections/Iterable", "java.lang.Iterable")
    put("kotlin/collections/MutableIterable", "java.lang.Iterable")
}
