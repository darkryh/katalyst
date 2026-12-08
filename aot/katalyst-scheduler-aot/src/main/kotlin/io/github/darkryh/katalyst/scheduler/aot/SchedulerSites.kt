package io.github.darkryh.katalyst.scheduler.aot

import io.github.darkryh.katalyst.aot.spi.boxedName
import io.github.darkryh.katalyst.aot.spi.internalName
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.SchedulerBytecode.MethodRef
import io.github.darkryh.katalyst.discovery.model.SchedulerSection
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type

private const val CONTAINER = "Lio/github/darkryh/katalyst/core/di/KatalystContainer;"
private const val CONTINUATION = "Lkotlin/coroutines/Continuation;"
private const val OBJECT = "Ljava/lang/Object;"
private const val STRING = "Ljava/lang/String;"
private const val CALL_SITES_KT = "io/github/darkryh/katalyst/di/aot/AotCallSitesKt"
private const val SCHEDULER_ACCESS = "io/github/darkryh/katalyst/scheduler/lifecycle/SchedulerCallAccess"
private const val SITES_INTERFACE = "io/github/darkryh/katalyst/scheduler/lifecycle/SchedulerMethodSites"
private const val DISPATCH = "(I$OBJECT$CONTAINER$CONTINUATION)$OBJECT"
private const val INVOCATION = "($OBJECT$CONTAINER$CONTINUATION)$OBJECT"
private const val SHARD_SIZE = 128

/** Emits bounded dispatch classes over the scheduler's stable global site indices. */
internal class SchedulerSites {
    data class Call(val ref: MethodRef, val ownerInterface: Boolean, val static: Boolean, val direct: Boolean)

    class Argument(
        val parameter: SchedulerSection.Parameter,
        val target: Type,
        val maskBit: Int?,
        val unboxedDescriptor: String?,
        val accessible: Boolean,
    )

    private class Site(val call: Call, val suspend: Boolean, val arguments: List<Argument>, val description: String)

    private val sites = mutableListOf<Site>()

    fun isEmpty(): Boolean = sites.isEmpty()

    fun add(call: Call, suspend: Boolean, arguments: List<Argument>, description: String): Int {
        check(sites.size < SchedulerSection.MAX_SITES) { "Scheduler call site limit exceeded while linking $description" }
        return sites.size.also { sites += Site(call, suspend, arguments, description) }
    }

    fun finish(): Map<String, ByteArray> {
        if (sites.isEmpty()) return emptyMap()
        val name = CLASS.internalName()
        val chunks = sites.chunked(SHARD_SIZE)
        return buildMap {
            put(name, dispatcher(name, chunks.size))
            chunks.forEachIndexed { index, entries ->
                val shard = "${name}\$Shard$index"
                put(shard, shard(shard, entries))
            }
        }
    }

    private fun classWriter(name: String, vararg interfaces: String): ClassWriter =
        object : ClassWriter(COMPUTE_FRAMES or COMPUTE_MAXS) {
            override fun getCommonSuperClass(type1: String, type2: String): String = "java/lang/Object"
        }.apply { visit(V21, ACC_PUBLIC or ACC_FINAL or ACC_SUPER, name, null, "java/lang/Object", interfaces) }

    private fun ClassWriter.method(access: Int, name: String, descriptor: String, emit: MethodVisitor.() -> Unit) {
        visitMethod(access, name, descriptor, null, null).apply {
            visitCode()
            emit()
            visitMaxs(0, 0)
            visitEnd()
        }
    }

    private fun dispatcher(name: String, shards: Int): ByteArray {
        val writer = classWriter(name, SITES_INTERFACE)
        writer.method(ACC_PUBLIC, "<init>", "()V") {
            visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(RETURN)
        }
        writer.method(ACC_PUBLIC, "getSiteCount", "()I") {
            visitLdcInsn(sites.size)
            visitInsn(IRETURN)
        }
        writer.method(ACC_PUBLIC, "invoke", DISPATCH) {
            dispatch(shards, loadIndex = {
                visitVarInsn(ILOAD, 1)
                visitLdcInsn(SHARD_SIZE)
                visitInsn(IDIV)
            }) { index ->
                visitVarInsn(ILOAD, 1)
                visitLdcInsn(SHARD_SIZE)
                visitInsn(IREM)
                for (local in 2..4) visitVarInsn(ALOAD, local)
                visitMethodInsn(INVOKESTATIC, "${name}\$Shard$index", "invoke", DISPATCH, false)
            }
        }
        writer.visitEnd()
        return writer.toByteArray()
    }

    private fun shard(name: String, entries: List<Site>): ByteArray {
        val writer = classWriter(name)
        entries.forEachIndexed { index, site ->
            writer.method(ACC_PRIVATE or ACC_STATIC, "m$index", INVOCATION) { invoke(site) }
        }
        writer.method(ACC_STATIC, "invoke", DISPATCH) {
            dispatch(entries.size, loadIndex = { visitVarInsn(ILOAD, 0) }) { index ->
                for (local in 1..3) visitVarInsn(ALOAD, local)
                visitMethodInsn(INVOKESTATIC, name, "m$index", INVOCATION, false)
            }
        }
        writer.visitEnd()
        return writer.toByteArray()
    }

    private fun MethodVisitor.dispatch(
        count: Int, loadIndex: MethodVisitor.() -> Unit, loadCase: MethodVisitor.(Int) -> Unit,
    ) {
        val fallback = Label()
        val cases = Array(count) { Label() }
        loadIndex()
        visitTableSwitchInsn(0, count - 1, fallback, *cases)
        cases.forEachIndexed { index, label ->
            visitLabel(label)
            loadCase(index)
            visitInsn(ARETURN)
        }
        visitLabel(fallback)
        visitTypeInsn(NEW, "java/lang/IllegalStateException")
        visitInsn(DUP)
        visitLdcInsn("Invalid scheduler call-site index")
        visitMethodInsn(INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "($STRING)V", false)
        visitInsn(ATHROW)
    }

    /** Locals 0–2 hold receiver, container and continuation, with resolved values starting at local 3. */
    private fun MethodVisitor.invoke(site: Site) {
        site.arguments.forEachIndexed { index, arg ->
            val parameter = arg.parameter
            visitVarInsn(ALOAD, 1)
            if (arg.accessible) {
                visitLdcInsn(if (parameter.type.startsWith("[")) Type.getType(parameter.type.internalName())
                    else Type.getObjectType(parameter.type.internalName()))
            } else {
                visitVarInsn(ALOAD, 0)
                visitLdcInsn(parameter.type)
                visitMethodInsn(INVOKESTATIC, SCHEDULER_ACCESS, "parameterType", "($OBJECT$STRING)Ljava/lang/Class;", false)
            }
            nullableString(parameter.name)
            nullableString(parameter.qualifier)
            visitInsn(if (parameter.nullable) ICONST_1 else ICONST_0)
            visitInsn(if (arg.maskBit != null) ICONST_1 else ICONST_0)
            visitLdcInsn(site.description)
            visitMethodInsn(INVOKESTATIC, CALL_SITES_KT, "resolveAotParameter",
                "(${CONTAINER}Ljava/lang/Class;$STRING${STRING}ZZ$STRING)$OBJECT", false)
            visitVarInsn(ASTORE, 3 + index)
        }
        val call = site.call
        val ref = call.ref
        val masks = if (call.static) Type.getArgumentTypes(ref.descriptor).size -
            site.arguments.size - (if (site.suspend) 1 else 0) - 2 else 0
        if (call.direct) {
            visitVarInsn(ALOAD, 0)
            val owner = if (call.static) Type.getArgumentTypes(ref.descriptor)[0].internalName else ref.owner
            visitTypeInsn(CHECKCAST, owner)
            site.arguments.forEachIndexed { index, arg -> loadArgument(index, arg, boxed = false) }
            if (site.suspend) visitVarInsn(ALOAD, 2)
            repeat(masks) { mask -> loadMask(site.arguments, mask) }
            if (call.static) visitInsn(ACONST_NULL)
            val opcode = when {
                call.static -> INVOKESTATIC
                call.ownerInterface -> INVOKEINTERFACE
                else -> INVOKEVIRTUAL
            }
            visitMethodInsn(opcode, ref.owner, ref.name, ref.descriptor, call.ownerInterface)
        } else {
            visitVarInsn(ALOAD, 0)
            visitLdcInsn(ref.owner.replace('/', '.'))
            visitLdcInsn(ref.name)
            visitLdcInsn(ref.descriptor)
            visitInsn(if (call.static) ICONST_1 else ICONST_0)
            visitLdcInsn(site.arguments.size + (if (site.suspend) 1 else 0) + masks + (if (call.static) 1 else 0))
            visitTypeInsn(ANEWARRAY, "java/lang/Object")
            var slot = 0
            site.arguments.forEachIndexed { index, arg -> putArgument(slot++) { loadArgument(index, arg, boxed = true) } }
            if (site.suspend) putArgument(slot++) { visitVarInsn(ALOAD, 2) }
            repeat(masks) { mask ->
                putArgument(slot++) {
                    loadMask(site.arguments, mask)
                    box(Type.INT_TYPE)
                }
            }
            if (call.static) putArgument(slot) { visitInsn(ACONST_NULL) }
            visitMethodInsn(INVOKESTATIC, SCHEDULER_ACCESS, "invokeMember", "($OBJECT$STRING$STRING${STRING}Z[$OBJECT)$OBJECT", false)
        }
        visitInsn(ARETURN)
    }

    private fun MethodVisitor.nullableString(value: String?) {
        if (value == null) visitInsn(ACONST_NULL) else visitLdcInsn(value)
    }

    private fun MethodVisitor.putArgument(index: Int, emit: MethodVisitor.() -> Unit) {
        visitInsn(DUP)
        visitLdcInsn(index)
        emit()
        visitInsn(AASTORE)
    }

    private fun MethodVisitor.loadArgument(index: Int, argument: Argument, boxed: Boolean) {
        visitVarInsn(ALOAD, 3 + index)
        argument.unboxedDescriptor?.let { descriptor ->
            visitVarInsn(ALOAD, 0)
            visitLdcInsn(argument.parameter.type)
            visitLdcInsn(descriptor)
            visitMethodInsn(INVOKESTATIC, SCHEDULER_ACCESS, "unbox", "($OBJECT$OBJECT$STRING$STRING)$OBJECT", false)
        }

        val target = argument.target
        if (target.sort in Type.BOOLEAN..Type.DOUBLE) {
            val primitive = target.className.replaceFirstChar(Char::uppercaseChar)
            visitMethodInsn(INVOKESTATIC, CALL_SITES_KT, "aotUnskip$primitive", "($OBJECT)${target.descriptor}", false)
            if (boxed) box(target)
        } else {
            if (argument.maskBit != null) visitMethodInsn(INVOKESTATIC, CALL_SITES_KT, "aotUnskip", "($OBJECT)$OBJECT", false)
            if (!boxed) visitTypeInsn(CHECKCAST, target.internalName)
        }
    }

    private fun MethodVisitor.box(type: Type) {
        val boxed = type.boxedName().internalName()
        visitMethodInsn(INVOKESTATIC, boxed, "valueOf", "(${type.descriptor})L$boxed;", false)
    }

    private fun MethodVisitor.loadMask(arguments: List<Argument>, mask: Int) {
        visitInsn(ICONST_0)
        arguments.forEachIndexed { index, argument ->
            val bit = argument.maskBit
            if (bit != null && bit / 32 == mask) {
                visitVarInsn(ALOAD, 3 + index)
                visitLdcInsn(1 shl (bit % 32))
                visitMethodInsn(INVOKESTATIC, CALL_SITES_KT, "aotSkipBit", "(${OBJECT}I)I", false)
                visitInsn(IOR)
            }
        }
    }

    companion object {
        /** Binary name of the generated entry point. */
        const val CLASS: String = "${PlanFormat.GENERATED_PACKAGE}.KatalystSchedulerSites"
    }
}
