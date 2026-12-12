package io.github.darkryh.katalyst.scheduler.aot

import io.github.darkryh.katalyst.aot.spi.AccessHelpers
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
private const val SITES_INTERFACE = "io/github/darkryh/katalyst/scheduler/lifecycle/SchedulerMethodSites"
private const val DISPATCH = "(I$OBJECT$CONTAINER$CONTINUATION)$OBJECT"
private const val INVOCATION = "($OBJECT$CONTAINER$CONTINUATION)$OBJECT"
private const val SHARD_SIZE = 128

/** Emits bounded dispatch classes over the scheduler's stable global site indices. */
internal class SchedulerSites {
    /** A call that is not [direct] names a member or type that only the package of its owner can. */
    data class Call(val ref: MethodRef, val ownerInterface: Boolean, val static: Boolean, val direct: Boolean)

    class Argument(
        val parameter: SchedulerSection.Parameter,
        val target: Type,
        val maskBit: Int?,
        val unboxedDescriptor: String?,
        val accessible: Boolean,
    )

    private class Site(
        val call: Call, val suspend: Boolean, val arguments: List<Argument>, val description: String,
        val literals: List<AccessHelpers.Method?>, val unboxers: List<AccessHelpers.Method?>,
    ) {
        var helper: AccessHelpers.Method? = null
    }

    private val sites = mutableListOf<Site>()
    private val helpers = AccessHelpers("S")

    fun isEmpty(): Boolean = sites.isEmpty()

    fun add(call: Call, suspend: Boolean, arguments: List<Argument>, description: String): Int {
        check(sites.size < SchedulerSection.MAX_SITES) { "Scheduler call site limit exceeded while linking $description" }
        val site = Site(call, suspend, arguments, description,
            arguments.map { if (it.accessible) null else helpers.literal(it.parameter.type, public = false) },
            arguments.map { arg -> arg.unboxedDescriptor?.let { helpers.unbox(arg.parameter.type, it, arg.accessible) } })
        if (!call.direct) site.helper = helpers.method(call.ref.owner.substringBeforeLast('/', ""), INVOCATION) { invoke(site) }
        return sites.size.also { sites += site }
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
            putAll(helpers.finish())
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
            if (site.call.direct) writer.method(ACC_PRIVATE or ACC_STATIC, "m$index", INVOCATION) { invoke(site) }
        }
        writer.method(ACC_STATIC, "invoke", DISPATCH) {
            dispatch(entries.size, loadIndex = { visitVarInsn(ILOAD, 0) }) { index ->
                for (local in 1..3) visitVarInsn(ALOAD, local)
                entries[index].helper?.call(this) ?: visitMethodInsn(INVOKESTATIC, name, "m$index", INVOCATION, false)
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
            site.literals[index]?.call(this) ?: visitLdcInsn(AccessHelpers.literalOf(parameter.type))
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
        visitVarInsn(ALOAD, 0)
        val owner = if (call.static) Type.getArgumentTypes(ref.descriptor)[0].internalName else ref.owner
        visitTypeInsn(CHECKCAST, owner)
        site.arguments.forEachIndexed { index, arg -> loadArgument(index, arg, site.unboxers[index]) }
        if (site.suspend) visitVarInsn(ALOAD, 2)
        repeat(masks) { mask -> loadMask(site.arguments, mask) }
        if (call.static) visitInsn(ACONST_NULL)
        val opcode = when {
            call.static -> INVOKESTATIC
            call.ownerInterface -> INVOKEINTERFACE
            else -> INVOKEVIRTUAL
        }
        visitMethodInsn(opcode, ref.owner, ref.name, ref.descriptor, call.ownerInterface)
        visitInsn(ARETURN)
    }

    private fun MethodVisitor.nullableString(value: String?) {
        if (value == null) visitInsn(ACONST_NULL) else visitLdcInsn(value)
    }

    private fun MethodVisitor.loadArgument(index: Int, argument: Argument, unboxer: AccessHelpers.Method?) {
        visitVarInsn(ALOAD, 3 + index)
        unboxer?.call(this)
        val target = argument.target
        if (target.sort in Type.BOOLEAN..Type.DOUBLE) {
            val primitive = target.className.replaceFirstChar(Char::uppercaseChar)
            visitMethodInsn(INVOKESTATIC, CALL_SITES_KT, "aotUnskip$primitive", "($OBJECT)${target.descriptor}", false)
        } else {
            if (argument.maskBit != null) visitMethodInsn(INVOKESTATIC, CALL_SITES_KT, "aotUnskip", "($OBJECT)$OBJECT", false)
            visitTypeInsn(CHECKCAST, target.internalName)
        }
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
