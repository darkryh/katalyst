package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.discovery.model.PlanDependency
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import java.io.File

internal const val DI_AOT = "io/github/darkryh/katalyst/di/aot"
private const val CONTAINER = "Lio/github/darkryh/katalyst/core/di/KatalystContainer;"
private const val OBJECT = "Ljava/lang/Object;"

internal class CallSiteEmitter(private val output: File) {
    fun constructor(index: Int, owner: String, descriptor: String, dependencies: List<PlanDependency>): String =
        emit("Constructor$index", "$DI_AOT/AotConstructor", "create", "($CONTAINER)$OBJECT") {
            val targets = dependencies.map { dependency ->
                if (dependency.type.startsWith("[")) Type.getType(dependency.type.internalName())
                else Type.getObjectType(dependency.type.internalName())
            }
            dependencies.forEachIndexed { index, dependency ->
                visitVarInsn(ALOAD, 1)
                visitLdcInsn(targets[index])
                stringOrNull(dependency.name)
                stringOrNull(dependency.qualifier)
                visitInsn(if (dependency.nullable) ICONST_1 else ICONST_0)
                visitLdcInsn(Type.getObjectType(owner))
                visitMethodInsn(INVOKESTATIC, "$DI_AOT/AotCallSitesKt", "resolveAotParameter",
                    "(${CONTAINER}Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;ZLjava/lang/Class;)$OBJECT", false)
                visitVarInsn(ASTORE, index + 2)
            }
            // Reflective invocation resolves every argument before the constructor can initialize
            // its owner. Keep that order even though NEW itself can trigger class initialization.
            visitTypeInsn(NEW, owner)
            visitInsn(DUP)
            Type.getArgumentTypes(descriptor).forEachIndexed { index, type ->
                val target = targets[index]
                visitVarInsn(ALOAD, index + 2)
                visitTypeInsn(CHECKCAST, target.internalName)
                if (type.sort in Type.BOOLEAN..Type.DOUBLE) {
                    val method = if (type.sort == Type.CHAR) "charValue" else "${type.className}Value"
                    visitMethodInsn(INVOKEVIRTUAL, target.internalName, method, "()" + type.descriptor, false)
                }
            }
            visitMethodInsn(INVOKESPECIAL, owner, "<init>", descriptor, false)
            visitInsn(ARETURN)
        }

    fun route(index: Int, owner: String, method: String, descriptor: String): String =
        emit("Route$index", "$DI_AOT/AotRouteInstaller", "install", "($OBJECT)V") {
            visitVarInsn(ALOAD, 1)
            visitTypeInsn(CHECKCAST, Type.getArgumentTypes(descriptor).single().internalName)
            visitMethodInsn(INVOKESTATIC, owner, method, descriptor, false)
            if (Type.getReturnType(descriptor) != Type.VOID_TYPE) visitInsn(POP)
            visitInsn(RETURN)
        }

    private fun emit(
        simpleName: String, contract: String, method: String, descriptor: String, body: MethodVisitor.() -> Unit,
    ): String {
        val name = PlanFormat.GENERATED_PACKAGE.internalName() + "/" + simpleName
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        writer.visit(V21, ACC_PUBLIC or ACC_FINAL or ACC_SUPER, name, null, "java/lang/Object", arrayOf(contract))
        writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        writer.visitMethod(ACC_PUBLIC, method, descriptor, null, null).apply {
            visitCode()
            body()
            visitMaxs(0, 0)
            visitEnd()
        }
        writer.visitEnd()
        output.resolve("$name.class").apply {
            parentFile.mkdirs()
            writeBytes(writer.toByteArray())
        }
        return name.binaryName()
    }

    private fun MethodVisitor.stringOrNull(value: String?) {
        if (value == null) visitInsn(ACONST_NULL) else visitLdcInsn(value)
    }
}
