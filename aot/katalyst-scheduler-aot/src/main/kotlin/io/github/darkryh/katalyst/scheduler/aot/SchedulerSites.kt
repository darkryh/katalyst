package io.github.darkryh.katalyst.scheduler.aot

import io.github.darkryh.katalyst.aot.spi.internalName
import io.github.darkryh.katalyst.discovery.model.PlanDependency
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type

private const val CONTAINER = "Lio/github/darkryh/katalyst/core/di/KatalystContainer;"
private const val CONTINUATION = "Lkotlin/coroutines/Continuation;"
private const val OBJECT = "Ljava/lang/Object;"
private const val CALL_SITES_KT = "io/github/darkryh/katalyst/di/aot/AotCallSitesKt"
private const val SITES_INTERFACE = "io/github/darkryh/katalyst/di/aot/AotMethodSites"

/** Emits the generated class holding every direct scheduler method call site (one class, one `tableswitch`). */
internal class SchedulerSites {
    private class Site(
        val owner: String, val method: String, val descriptor: String, val suspend: Boolean,
        val dependencies: List<PlanDependency>, val description: String,
    )

    private val sites = mutableListOf<Site>()

    fun isEmpty(): Boolean = sites.isEmpty()

    fun add(
        owner: String, method: String, descriptor: String, suspend: Boolean, dependencies: List<PlanDependency>,
        description: String,
    ): Int = sites.size.also { sites += Site(owner, method, descriptor, suspend, dependencies, description) }

    /** Class bytes by internal name (empty when no method is directly callable). */
    fun finish(): Map<String, ByteArray> {
        if (sites.isEmpty()) return emptyMap()
        val name = CLASS.internalName()
        val writer = object : ClassWriter(COMPUTE_FRAMES or COMPUTE_MAXS) {
            override fun getCommonSuperClass(type1: String, type2: String): String = "java/lang/Object"
        }
        writer.visit(V21, ACC_PUBLIC or ACC_FINAL or ACC_SUPER, name, null, "java/lang/Object", arrayOf(SITES_INTERFACE))
        writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        val siteDescriptor = "($OBJECT$CONTAINER$CONTINUATION)$OBJECT"
        sites.forEachIndexed { index, site ->
            writer.visitMethod(ACC_PRIVATE or ACC_STATIC, "m$index", siteDescriptor, null, null).apply {
                visitCode()
                invoke(site)
                visitMaxs(0, 0)
                visitEnd()
            }
        }
        writer.visitMethod(ACC_PUBLIC, "invoke", "(I$OBJECT$CONTAINER$CONTINUATION)$OBJECT", null, null).apply {
            visitCode()
            val fallback = Label()
            val cases = Array(sites.size) { Label() }
            visitVarInsn(ILOAD, 1)
            visitTableSwitchInsn(0, sites.size - 1, fallback, *cases)
            cases.forEachIndexed { index, label ->
                visitLabel(label)
                visitVarInsn(ALOAD, 2)
                visitVarInsn(ALOAD, 3)
                visitVarInsn(ALOAD, 4)
                visitMethodInsn(INVOKESTATIC, name, "m$index", siteDescriptor, false)
                visitInsn(ARETURN)
            }
            visitLabel(fallback)
            visitTypeInsn(NEW, "java/lang/IllegalStateException")
            visitInsn(DUP)
            visitMethodInsn(INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "()V", false)
            visitInsn(ATHROW)
            visitMaxs(0, 0)
            visitEnd()
        }
        writer.visitEnd()
        return mapOf(name to writer.toByteArray())
    }

    /** Resolves every parameter first (as the reflective path does), then calls the method. Locals: 0 receiver, 1 container, 2 continuation, 3+ arguments. */
    private fun MethodVisitor.invoke(site: Site) {
        val targets = site.dependencies.map { dependency ->
            if (dependency.type.startsWith("[")) Type.getType(dependency.type.internalName())
            else Type.getObjectType(dependency.type.internalName())
        }
        site.dependencies.forEachIndexed { index, dependency ->
            visitVarInsn(ALOAD, 1)
            visitLdcInsn(targets[index])
            if (dependency.name == null) visitInsn(ACONST_NULL) else visitLdcInsn(dependency.name)
            if (dependency.qualifier == null) visitInsn(ACONST_NULL) else visitLdcInsn(dependency.qualifier)
            visitInsn(if (dependency.nullable) ICONST_1 else ICONST_0)
            visitInsn(ICONST_0)
            visitLdcInsn(site.description)
            visitMethodInsn(INVOKESTATIC, CALL_SITES_KT, "resolveAotParameter",
                "(${CONTAINER}Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;ZZLjava/lang/String;)$OBJECT", false)
            visitVarInsn(ASTORE, 3 + index)
        }
        visitVarInsn(ALOAD, 0)
        visitTypeInsn(CHECKCAST, site.owner)
        val arguments = Type.getArgumentTypes(site.descriptor).let { if (site.suspend) it.dropLast(1) else it.toList() }
        arguments.forEachIndexed { index, type ->
            visitVarInsn(ALOAD, 3 + index)
            val target = targets[index]
            if (type.sort in Type.BOOLEAN..Type.DOUBLE) {
                visitTypeInsn(CHECKCAST, target.internalName)
                val method = if (type.sort == Type.CHAR) "charValue" else "${type.className}Value"
                visitMethodInsn(INVOKEVIRTUAL, target.internalName, method, "()" + type.descriptor, false)
            } else {
                visitTypeInsn(CHECKCAST, target.internalName)
            }
        }
        if (site.suspend) visitVarInsn(ALOAD, 2)
        visitMethodInsn(INVOKEVIRTUAL, site.owner, site.method, site.descriptor, false)
        visitInsn(ARETURN)
    }

    companion object {
        /** Binary name of the generated class. */
        const val CLASS: String = "${PlanFormat.GENERATED_PACKAGE}.KatalystSchedulerSites"
    }
}
