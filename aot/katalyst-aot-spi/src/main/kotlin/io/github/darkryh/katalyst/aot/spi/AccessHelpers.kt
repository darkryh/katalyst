package io.github.darkryh.katalyst.aot.spi

import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type

private const val OBJECT = "Ljava/lang/Object;"
private const val SITE_SUPPORT = "io/github/darkryh/katalyst/di/aot/AotCallSitesKt"

/**
 * Collects the static methods generated code calls, in classes inside the package each method needs. A file-private or
 * nested private Kotlin class is package-private in bytecode, so a method in its package reaches it without reflection.
 * A class holds at most [CLASS_SIZE] methods. [label] keeps the class names of several users of one package apart.
 */
class AccessHelpers(private val label: String = "") {
    /** A generated static method: a JVM internal [owner], a [name] and a [descriptor]. */
    class Method(val owner: String, val name: String, val descriptor: String) {
        fun call(visitor: MethodVisitor) = visitor.visitMethodInsn(INVOKESTATIC, owner, name, descriptor, false)
    }

    private class Helper(val name: String, val writer: ClassWriter, var methods: Int = 0)

    private val current = linkedMapOf<String, Helper>()
    private val full = mutableListOf<Helper>()
    private val counts = hashMapOf<String, Int>()
    private val shared = hashMapOf<List<String>, Method>()

    /** Writes one method in [packageName] (JVM internal form), or in the generated package when it is null. */
    fun method(packageName: String?, descriptor: String, emit: MethodVisitor.() -> Unit): Method {
        val location = packageName ?: PlanFormat.GENERATED_PACKAGE.internalName()
        val helper = current[location]?.takeIf { it.methods < CLASS_SIZE } ?: open(location)
        val method = Method(helper.name, "m${helper.methods++}", descriptor)
        helper.writer.visitMethod(ACC_PUBLIC or ACC_STATIC, method.name, descriptor, null, null).apply {
            visitCode()
            emit()
            visitMaxs(0, 0)
            visitEnd()
        }
        return method
    }

    /** `() -> Class` returning the literal of [type] (a binary name), which loads it but does not initialize it. */
    fun literal(type: String, public: Boolean): Method = shared.getOrPut(listOf(type)) {
        method(packageOf(type, public), "()Ljava/lang/Class;") {
            visitLdcInsn(literalOf(type))
            visitInsn(ARETURN)
        }
    }

    /**
     * `(Object) -> Object` turning a value-class instance into the boxed value its JVM parameter takes. Null and the
     * marker of a skipped default pass through.
     */
    fun unbox(type: String, descriptor: String, public: Boolean): Method = shared.getOrPut(listOf(type, descriptor)) {
        method(packageOf(type, public), "($OBJECT)$OBJECT") {
            val unchanged = Label()
            visitVarInsn(ALOAD, 0)
            visitJumpInsn(IFNULL, unchanged)
            visitVarInsn(ALOAD, 0)
            visitInsn(ICONST_1)
            visitMethodInsn(INVOKESTATIC, SITE_SUPPORT, "aotSkipBit", "(${OBJECT}I)I", false)
            visitJumpInsn(IFNE, unchanged)
            visitVarInsn(ALOAD, 0)
            visitTypeInsn(CHECKCAST, type.internalName())
            visitMethodInsn(INVOKEVIRTUAL, type.internalName(), "unbox-impl", "()$descriptor", false)
            val target = Type.getType(descriptor)
            if (target.sort in Type.BOOLEAN..Type.DOUBLE) {
                val boxed = target.boxedName().internalName()
                visitMethodInsn(INVOKESTATIC, boxed, "valueOf", "($descriptor)L$boxed;", false)
            }
            visitInsn(ARETURN)
            visitLabel(unchanged)
            visitVarInsn(ALOAD, 0)
            visitInsn(ARETURN)
        }
    }

    /** The generated classes by JVM internal name. Call once. */
    fun finish(): Map<String, ByteArray> = (full + current.values).associate { helper ->
        helper.writer.visitEnd()
        helper.name to helper.writer.toByteArray()
    }

    private fun open(location: String): Helper {
        current.remove(location)?.let(full::add)
        val index = counts.merge(location, 1, Int::plus)!! - 1
        val name = (if (location.isEmpty()) "" else "$location/") + PlanFormat.ACCESS_HELPER_PREFIX + label + index
        val writer = object : ClassWriter(COMPUTE_FRAMES or COMPUTE_MAXS) {
            override fun getCommonSuperClass(type1: String, type2: String): String = "java/lang/Object"
        }
        writer.visit(V21, ACC_PUBLIC or ACC_FINAL or ACC_SUPER, name, null, "java/lang/Object", null)
        return Helper(name, writer).also { current[location] = it }
    }

    companion object {
        private const val CLASS_SIZE = 256

        /** The literal of a class or array given by its binary name. */
        fun literalOf(type: String): Type =
            if (type.startsWith("[")) Type.getType(type.internalName()) else Type.getObjectType(type.internalName())

        /** The class whose access decides whether [type] can be named: itself, or the element of an array. Null for primitives. */
        fun elementOf(type: String): String? {
            val literal = literalOf(type)
            val element = if (literal.sort == Type.ARRAY) literal.elementType else literal
            return element.className.takeIf { element.sort == Type.OBJECT }
        }

        private fun packageOf(type: String, public: Boolean): String? =
            if (public) null else elementOf(type)!!.substringBeforeLast('.', "").internalName()
    }
}
