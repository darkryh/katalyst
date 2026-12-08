package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.discovery.model.PlanDependency
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import java.io.File

internal const val DI_AOT = "io/github/darkryh/katalyst/di/aot"
private const val CONTAINER = "Lio/github/darkryh/katalyst/core/di/KatalystContainer;"
private const val OBJECT = "Ljava/lang/Object;"
private const val CALL_SITES_KT = "$DI_AOT/AotCallSitesKt"

/**
 * Emits one class, [PlanFormat.CALL_SITES], holding every direct call site as a private static method behind two
 * `tableswitch` dispatchers (`create`, `install`). A component whose class or constructor is not public from
 * the generated package gets a tiny public helper class in the component's own package instead, which the
 * dispatcher calls; that keeps a single class load for the common case.
 */
internal class CallSiteEmitter(private val output: File) {
    private sealed interface Site {
        class Inline(val owner: String, val descriptor: String, val defaults: String?, val dependencies: List<PlanDependency>,
            val accessor: String?, val unboxed: Set<Int>) : Site
        class Helper(val name: String) : Site
        class Route(val owner: String, val method: String, val descriptor: String) : Site
    }

    private val constructors = mutableListOf<Site>()
    private val routes = mutableListOf<Site.Route>()

    /** Registers a constructor call site and returns its index in the `create` table. */
    fun constructor(
        owner: String, descriptor: String, defaultsDescriptor: String?, dependencies: List<PlanDependency>, helper: Boolean,
        accessorDescriptor: String? = null, unboxed: Set<Int> = emptySet(),
    ): Int {
        val index = constructors.size
        constructors += if (helper) {
            val packageName = owner.substringBeforeLast('/', "")
            val name = (if (packageName.isEmpty()) "" else "$packageName/") + PlanFormat.ACCESS_HELPER_PREFIX + index
            writeClass(name, null, emptyArray()) { writer ->
                writer.visitMethod(ACC_PUBLIC or ACC_STATIC, "create", "($CONTAINER)$OBJECT", null, null).apply {
                    visitCode()
                    construct(owner, descriptor, defaultsDescriptor, dependencies, accessorDescriptor, unboxed)
                    visitMaxs(0, 0)
                    visitEnd()
                }
            }
            Site.Helper(name)
        } else Site.Inline(owner, descriptor, defaultsDescriptor, dependencies, accessorDescriptor, unboxed)
        return index
    }

    /** Registers a route call site and returns its index in the `install` table. */
    fun route(owner: String, method: String, descriptor: String): Int {
        routes += Site.Route(owner, method, descriptor)
        return routes.size - 1
    }

    /** Writes the dispatcher class. Always written, so a linked application has exactly one. */
    fun finish() {
        val name = PlanFormat.CALL_SITES.internalName()
        writeClass(name, null, arrayOf("$DI_AOT/AotCallSites")) { writer ->
            writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).apply {
                visitCode()
                visitVarInsn(ALOAD, 0)
                visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitInsn(RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            constructors.forEachIndexed { index, site ->
                if (site is Site.Inline) {
                    writer.visitMethod(ACC_PRIVATE or ACC_STATIC, "c$index", "($CONTAINER)$OBJECT", null, null).apply {
                        visitCode()
                        construct(site.owner, site.descriptor, site.defaults, site.dependencies, site.accessor, site.unboxed)
                        visitMaxs(0, 0)
                        visitEnd()
                    }
                }
            }
            routes.forEachIndexed { index, site ->
                writer.visitMethod(ACC_PRIVATE or ACC_STATIC, "r$index", "($OBJECT)V", null, null).apply {
                    visitCode()
                    visitVarInsn(ALOAD, 0)
                    visitTypeInsn(CHECKCAST, Type.getArgumentTypes(site.descriptor).single().internalName)
                    visitMethodInsn(INVOKESTATIC, site.owner, site.method, site.descriptor, false)
                    if (Type.getReturnType(site.descriptor) != Type.VOID_TYPE) visitInsn(POP)
                    visitInsn(RETURN)
                    visitMaxs(0, 0)
                    visitEnd()
                }
            }
            writer.visitMethod(ACC_PUBLIC, "create", "(I$CONTAINER)$OBJECT", null, null).apply {
                visitCode()
                dispatch(constructors.size, 2) { index ->
                    when (val site = constructors[index]) {
                        is Site.Inline -> visitMethodInsn(INVOKESTATIC, name, "c$index", "($CONTAINER)$OBJECT", false)
                        is Site.Helper -> visitMethodInsn(INVOKESTATIC, site.name, "create", "($CONTAINER)$OBJECT", false)
                        else -> error("route in constructor table")
                    }
                    visitInsn(ARETURN)
                }
                visitMaxs(0, 0)
                visitEnd()
            }
            writer.visitMethod(ACC_PUBLIC, "install", "(I$OBJECT)V", null, null).apply {
                visitCode()
                dispatch(routes.size, 2) { index ->
                    visitMethodInsn(INVOKESTATIC, name, "r$index", "($OBJECT)V", false)
                    visitInsn(RETURN)
                }
                visitMaxs(0, 0)
                visitEnd()
            }
        }
    }

    /** `switch (index)` over [count] cases; each case loads the argument in [argumentSlot] and runs [call]. */
    private fun MethodVisitor.dispatch(count: Int, argumentSlot: Int, call: MethodVisitor.(Int) -> Unit) {
        val fallback = Label()
        if (count > 0) {
            val cases = Array(count) { Label() }
            visitVarInsn(ILOAD, 1)
            visitTableSwitchInsn(0, count - 1, fallback, *cases)
            cases.forEachIndexed { index, label ->
                visitLabel(label)
                visitFrame(F_SAME, 0, null, 0, null)
                visitVarInsn(ALOAD, argumentSlot)
                call(index)
            }
            visitLabel(fallback)
            visitFrame(F_SAME, 0, null, 0, null)
        }
        visitTypeInsn(NEW, "java/lang/IllegalStateException")
        visitInsn(DUP)
        visitMethodInsn(INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "()V", false)
        visitInsn(ATHROW)
    }

    /**
     * Resolves every parameter first, then constructs. Reflective invocation resolves every argument before the
     * constructor can initialize its owner, so keep that order even though NEW itself can trigger class
     * initialization. Straight-line code: no branches, so no stack map frames are needed.
     */
    private fun MethodVisitor.construct(
        owner: String, descriptor: String, defaults: String?, dependencies: List<PlanDependency>,
        accessor: String?, unboxed: Set<Int>,
    ) {
        val targets = dependencies.map { dependency ->
            if (dependency.type.startsWith("[")) Type.getType(dependency.type.internalName())
            else Type.getObjectType(dependency.type.internalName())
        }
        dependencies.forEachIndexed { index, dependency ->
            visitVarInsn(ALOAD, 0)
            visitLdcInsn(targets[index])
            stringOrNull(dependency.name)
            stringOrNull(dependency.qualifier)
            visitInsn(if (dependency.nullable) ICONST_1 else ICONST_0)
            visitInsn(if (dependency.optional) ICONST_1 else ICONST_0)
            visitLdcInsn(Type.getObjectType(owner))
            visitMethodInsn(INVOKESTATIC, CALL_SITES_KT, "resolveAotParameter",
                "(${CONTAINER}Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;ZZLjava/lang/Class;)$OBJECT", false)
            visitVarInsn(ASTORE, index + 1)
        }
        visitTypeInsn(NEW, owner)
        visitInsn(DUP)
        // An accessor's trailing DefaultConstructorMarker is not a parameter.
        val parameters = Type.getArgumentTypes(accessor ?: descriptor).let { if (accessor != null) it.dropLast(1) else it.toList() }
        parameters.forEachIndexed { index, type ->
            val target = targets[index]
            visitVarInsn(ALOAD, index + 1)
            val optional = dependencies[index].optional
            if (index in unboxed) {
                visitTypeInsn(CHECKCAST, target.internalName)
                visitMethodInsn(INVOKEVIRTUAL, target.internalName, "unbox-impl", "()" + type.descriptor, false)
            } else if (type.sort in Type.BOOLEAN..Type.DOUBLE) {
                if (optional) {
                    visitMethodInsn(INVOKESTATIC, CALL_SITES_KT, "aotUnskip" + type.className.replaceFirstChar(Char::uppercase),
                        "($OBJECT)${type.descriptor}", false)
                } else {
                    visitTypeInsn(CHECKCAST, target.internalName)
                    val method = if (type.sort == Type.CHAR) "charValue" else "${type.className}Value"
                    visitMethodInsn(INVOKEVIRTUAL, target.internalName, method, "()" + type.descriptor, false)
                }
            } else {
                if (optional) visitMethodInsn(INVOKESTATIC, CALL_SITES_KT, "aotUnskip", "($OBJECT)$OBJECT", false)
                visitTypeInsn(CHECKCAST, target.internalName)
            }
        }
        if (accessor != null) {
            visitInsn(ACONST_NULL)
            visitMethodInsn(INVOKESPECIAL, owner, "<init>", accessor, false)
        } else if (defaults == null) {
            visitMethodInsn(INVOKESPECIAL, owner, "<init>", descriptor, false)
        } else {
            // Kotlin's synthetic constructor: the same arguments, one bit mask per 32 parameters (set for
            // every parameter that keeps its default), and a null DefaultConstructorMarker.
            val masks = (dependencies.size + 31) / 32
            for (mask in 0 until masks) {
                visitInsn(ICONST_0)
                dependencies.forEachIndexed { index, dependency ->
                    if (dependency.optional && index / 32 == mask) {
                        visitVarInsn(ALOAD, index + 1)
                        visitLdcInsn(1 shl (index % 32))
                        visitMethodInsn(INVOKESTATIC, CALL_SITES_KT, "aotSkipBit", "(${OBJECT}I)I", false)
                        visitInsn(IOR)
                    }
                }
            }
            visitInsn(ACONST_NULL)
            visitMethodInsn(INVOKESPECIAL, owner, "<init>", defaults, false)
        }
        visitInsn(ARETURN)
    }

    private fun writeClass(
        name: String, superName: String?, interfaces: Array<String>, members: (ClassWriter) -> Unit,
    ) {
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        writer.visit(V21, ACC_PUBLIC or ACC_FINAL or ACC_SUPER, name, null, superName ?: "java/lang/Object", interfaces)
        members(writer)
        writer.visitEnd()
        output.resolve("$name.class").apply {
            parentFile.mkdirs()
            writeBytes(writer.toByteArray())
        }
    }

    private fun MethodVisitor.stringOrNull(value: String?) {
        if (value == null) visitInsn(ACONST_NULL) else visitLdcInsn(value)
    }
}
