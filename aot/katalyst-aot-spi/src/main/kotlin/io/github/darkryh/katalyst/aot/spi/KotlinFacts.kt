package io.github.darkryh.katalyst.aot.spi

import org.objectweb.asm.Type
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode
import kotlin.metadata.KmClassifier
import kotlin.metadata.KmType
import kotlin.metadata.KmTypeParameter
import kotlin.metadata.jvm.KotlinClassMetadata

/** Helpers shared by the linker and contributors for reading Kotlin declarations off class files. */
object KotlinFacts {
    private const val INJECT_NAMED = "Lio/github/darkryh/katalyst/di/injection/InjectNamed;"

    fun readMetadata(owner: ClassNode): KotlinClassMetadata? {
        val annotation = owner.visibleAnnotations.orEmpty().firstOrNull { it.desc == "Lkotlin/Metadata;" } ?: return null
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

    /** The `@InjectNamed` qualifier of parameter [index], or null. */
    fun qualifier(method: MethodNode, index: Int): String? =
        method.visibleParameterAnnotations?.getOrNull(index)?.firstOrNull { it.desc == INJECT_NAMED }
            ?.values?.getOrNull(1) as? String

    /**
     * The class the container is asked for when [type] is a parameter or property type: the JVM erasure of the Kotlin
     * type (first non-interface upper bound of a type variable), with Kotlin built-ins mapped to their JVM classes.
     */
    fun erasedType(type: KmType, parameters: List<KmTypeParameter>, argument: Type?, facts: (String) -> ClassNode?): String =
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
                    val access = name?.let(facts)?.access
                    access != null && access and (Opcodes.ACC_INTERFACE or Opcodes.ACC_ANNOTATION) == 0
                } ?: bounds.firstOrNull()
                if (selected != null && selected.classifier !is KmClassifier.TypeParameter) {
                    erasedType(selected, parameters, argument, facts)
                } else argument?.boxedName() ?: "java.lang.Object"
            }
            is KmClassifier.TypeAlias -> argument?.boxedName() ?: "java.lang.Object"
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
}

fun Type.boxedName(): String = when (sort) {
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

fun String.binaryName(): String = replace('/', '.')
fun String.internalName(): String = replace('.', '/')
