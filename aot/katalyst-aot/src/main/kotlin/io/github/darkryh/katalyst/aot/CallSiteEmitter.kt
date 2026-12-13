package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.aot.spi.AccessHelpers
import io.github.darkryh.katalyst.aot.spi.boxedName
import io.github.darkryh.katalyst.discovery.model.PlanDependency
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import java.io.File

internal const val DI_AOT = "io/github/darkryh/katalyst/di/aot"
private const val CONTAINER = "Lio/github/darkryh/katalyst/core/di/KatalystContainer;"
private const val OBJECT = "Ljava/lang/Object;"
private const val CLASS = "Ljava/lang/Class;"
private const val STRING = "Ljava/lang/String;"
private const val CALL_SITES_KT = "$DI_AOT/AotCallSitesKt"

/**
 * Emits the registry behind [PlanFormat.CALL_SITES]: stable indices for class literals, constructors, routes, tables
 * and injectable properties. Large tables use bounded dispatch classes. [public] tells whether a type can be named
 * from any package. Everything else is reached from its own package.
 */
internal class CallSiteEmitter(private val output: File, private val public: (String) -> Boolean = { true }) {
    /** One registry method and its cases. A case gets the first of the consecutive locals that hold the arguments. */
    private class Table(val method: String, val descriptor: String) {
        val sites = mutableListOf<MethodVisitor.(Int) -> Unit>()

        fun add(site: MethodVisitor.(Int) -> Unit): Int = sites.size.also { sites += site }
    }

    private val helpers = AccessHelpers()
    private val constructors = Table("create", "($CONTAINER)$OBJECT")
    private val routes = Table("install", "($OBJECT$CONTAINER)V")
    private val types = Table("type", "()$CLASS")
    private val tables = Table("table", "()$OBJECT")
    private val reads = Table("read", "($OBJECT)$OBJECT")
    private val writes = Table("write", "($OBJECT$OBJECT)V")

    /** Registers a class literal and returns its index in the `type` table. */
    fun type(name: String): Int {
        val literal = helpers.literal(name).takeUnless { nameable(name, null) }
        return types.add { if (literal == null) visitLdcInsn(AccessHelpers.literalOf(name)) else literal.call(this) }
    }

    /**
     * Registers a constructor call site and returns its index in the `create` table. [helper] places the call in the
     * package of [owner]. A value class is built through `constructor-impl` and boxed.
     */
    fun constructor(
        owner: String, descriptor: String, defaultsDescriptor: String?, dependencies: List<PlanDependency>, helper: Boolean,
        accessorDescriptor: String? = null,
    ): Int {
        val location = if (helper) packageOf(owner) else null
        val arguments = arguments(dependencies, Type.getArgumentTypes(descriptor).take(dependencies.size), 0, location)
        val underlying = Type.getReturnType(descriptor).takeUnless { it == Type.VOID_TYPE }
        val name = if (underlying == null) "<init>" else "constructor-impl"
        val site = helpers.method(location, constructors.descriptor) {
            // Reflective invocation resolves every argument before the constructor can initialize its owner, so keep
            // that order even though NEW itself can trigger class initialization.
            resolve(arguments, container = 0, first = 1) {
                visitLdcInsn(Type.getObjectType(owner))
                CLASS
            }
            if (underlying == null) {
                visitTypeInsn(NEW, owner)
                visitInsn(DUP)
            }
            load(arguments, 1)
            val opcode = if (underlying == null) INVOKESPECIAL else INVOKESTATIC
            if (defaultsDescriptor != null) {
                masks(arguments, 1)
                visitMethodInsn(opcode, owner, if (underlying == null) name else "$name\$default", defaultsDescriptor, false)
            } else {
                // An accessor's trailing DefaultConstructorMarker is not a parameter.
                if (accessorDescriptor != null) visitInsn(ACONST_NULL)
                visitMethodInsn(opcode, owner, name, accessorDescriptor ?: descriptor, false)
            }
            if (underlying != null) {
                visitMethodInsn(INVOKESTATIC, owner, "box-impl", "(${underlying.descriptor})L$owner;", false)
            }
            visitInsn(ARETURN)
        }
        return constructors.add(site.withArguments())
    }

    /**
     * Registers a route call site and returns its index in the `install` table. [defaultsDescriptor] is the `$default`
     * bridge, whose mask also counts the [maskOffset] value parameters before the resolved ones.
     */
    fun route(
        owner: String, method: String, descriptor: String, dependencies: List<PlanDependency> = emptyList(),
        defaultsDescriptor: String? = null, maskOffset: Int = 0, helper: Boolean = false,
    ): Int {
        val location = if (helper) packageOf(owner) else null
        val parameters = Type.getArgumentTypes(descriptor)
        val arguments = arguments(dependencies, parameters.drop(1), maskOffset, location)
        val site = helpers.method(location, routes.descriptor) {
            resolve(arguments, container = 1, first = 2) {
                visitLdcInsn("route function ${owner.binaryName()}.$method")
                STRING
            }
            visitVarInsn(ALOAD, 0)
            visitTypeInsn(CHECKCAST, parameters.first().internalName)
            load(arguments, 2)
            if (defaultsDescriptor == null) visitMethodInsn(INVOKESTATIC, owner, method, descriptor, false) else {
                masks(arguments, 2, maskOffset)
                visitMethodInsn(INVOKESTATIC, owner, "$method\$default", defaultsDescriptor, false)
            }
            if (Type.getReturnType(descriptor) != Type.VOID_TYPE) visitInsn(POP)
            visitInsn(RETURN)
        }
        return routes.add(site.withArguments())
    }

    /** Registers a table held by the static [field] of [owner], or built by its no-argument constructor when null. */
    fun table(owner: String, field: String?, type: String, helper: Boolean): Int =
        tables.add(helpers.method(if (helper) packageOf(owner) else null, tables.descriptor) {
            if (field != null) visitFieldInsn(GETSTATIC, owner, field, "L$type;") else {
                visitTypeInsn(NEW, owner)
                visitInsn(DUP)
                visitMethodInsn(INVOKESPECIAL, owner, "<init>", "()V", false)
            }
            visitInsn(ARETURN)
        }.withArguments())

    /** Registers the read of an instance property of type [type] through [getter], or through [field] when null. */
    fun read(owner: ClassNode, getter: String?, field: String?, type: String, helper: Boolean): Int =
        reads.add(helpers.method(if (helper) packageOf(owner.name) else null, reads.descriptor) {
            visitVarInsn(ALOAD, 0)
            visitTypeInsn(CHECKCAST, owner.name)
            if (getter == null) visitFieldInsn(GETFIELD, owner.name, field, "L$type;") else instanceCall(owner, getter, "()L$type;")
            visitInsn(ARETURN)
        }.withArguments())

    /** Registers the write of an instance property of type [type] through [setter], or through [field] when null. */
    fun write(owner: ClassNode, setter: String?, field: String?, type: String, helper: Boolean): Int =
        writes.add(helpers.method(if (helper) packageOf(owner.name) else null, writes.descriptor) {
            visitVarInsn(ALOAD, 0)
            visitTypeInsn(CHECKCAST, owner.name)
            visitVarInsn(ALOAD, 1)
            visitTypeInsn(CHECKCAST, type)
            if (setter == null) visitFieldInsn(PUTFIELD, owner.name, field, "L$type;") else instanceCall(owner, setter, "(L$type;)V")
            visitInsn(RETURN)
        }.withArguments())

    private fun MethodVisitor.instanceCall(owner: ClassNode, name: String, descriptor: String) {
        val contract = owner.access and ACC_INTERFACE != 0
        visitMethodInsn(if (contract) INVOKEINTERFACE else INVOKEVIRTUAL, owner.name, name, descriptor, contract)
    }

    /** Writes the registry. Always written, so a linked application has exactly one. */
    fun finish() {
        for ((name, bytes) in helpers.finish()) writeClass(name, bytes)
        val name = PlanFormat.CALL_SITES.internalName()
        writeClass(name, arrayOf("$DI_AOT/AotCallSites")) { writer ->
            writer.body(ACC_PUBLIC, "<init>", "()V") {
                visitVarInsn(ALOAD, 0)
                visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitInsn(RETURN)
            }
            for (table in listOf(constructors, routes, types, tables, reads, writes)) emitTable(writer, name, table)
        }
    }

    private fun emitTable(writer: ClassWriter, name: String, table: Table) {
        val descriptor = "(I" + table.descriptor.drop(1)
        val opcode = if (Type.getReturnType(descriptor) == Type.VOID_TYPE) RETURN else ARETURN
        if (table.sites.size <= SHARD_SIZE) {
            writer.body(ACC_PUBLIC, table.method, descriptor) {
                dispatch(0, table.sites.size, 1) { index ->
                    table.sites[index](2)
                    visitInsn(opcode)
                }
            }
            return
        }
        val shards = table.sites.chunked(SHARD_SIZE)
        shards.forEachIndexed { shard, slice ->
            writeClass("${name}\$${table.method}$shard", emptyArray()) { split ->
                split.body(ACC_PUBLIC or ACC_STATIC, table.method, descriptor) {
                    dispatch(shard * SHARD_SIZE, slice.size, 0) { index ->
                        slice[index](1)
                        visitInsn(opcode)
                    }
                }
            }
        }
        writer.body(ACC_PUBLIC, table.method, descriptor) {
            dispatch(0, shards.size, 1, SHARD_SIZE) { shard ->
                visitVarInsn(ILOAD, 1)
                repeat(Type.getArgumentTypes(table.descriptor).size) { visitVarInsn(ALOAD, 2 + it) }
                visitMethodInsn(INVOKESTATIC, "${name}\$${table.method}$shard", table.method, descriptor, false)
                visitInsn(opcode)
            }
        }
    }

    /** A table case that passes its arguments on to this method. */
    private fun AccessHelpers.Method.withArguments(): MethodVisitor.(Int) -> Unit {
        val count = Type.getArgumentTypes(descriptor).size
        return { slot ->
            repeat(count) { visitVarInsn(ALOAD, slot + it) }
            call(this)
        }
    }

    private fun ClassWriter.body(access: Int, name: String, descriptor: String, emit: MethodVisitor.() -> Unit) {
        visitMethod(access, name, descriptor, null, null).apply {
            visitCode()
            emit()
            visitMaxs(0, 0)
            visitEnd()
        }
    }

    /** Emits a switch over a slice or over shard numbers. */
    private fun MethodVisitor.dispatch(countStart: Int, count: Int, indexSlot: Int, divisor: Int = 1,
        call: MethodVisitor.(Int) -> Unit,
    ) {
        val fallback = Label()
        if (count > 0) {
            val cases = Array(count) { Label() }
            visitVarInsn(ILOAD, indexSlot)
            if (divisor != 1) {
                visitLdcInsn(divisor)
                visitInsn(IDIV)
            }
            visitTableSwitchInsn(countStart, countStart + count - 1, fallback, *cases)
            cases.forEachIndexed { index, label ->
                visitLabel(label)
                visitFrame(F_SAME, 0, null, 0, null)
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

    private companion object {
        const val SHARD_SIZE = 256
    }

    /** A container request and the JVM parameter it fills. A mismatch between both is a value class (the linker checks). */
    private class Argument(
        val dependency: PlanDependency, val jvm: Type, val maskBit: Int,
        val literal: AccessHelpers.Method?, val unbox: AccessHelpers.Method?,
    )

    private fun arguments(dependencies: List<PlanDependency>, parameters: List<Type>, maskOffset: Int, location: String?) =
        dependencies.mapIndexed { index, dependency ->
            val type = dependency.type
            Argument(dependency, parameters[index], index + maskOffset,
                if (nameable(type, location)) null else helpers.literal(type),
                if (parameters[index].boxedName() == type) null
                else helpers.unbox(type, parameters[index].descriptor, nameable(type, null)))
        }

    private fun AccessHelpers.literal(type: String) = literal(type, nameable(type, null))

    private fun nameable(type: String, location: String?): Boolean {
        val element = AccessHelpers.elementOf(type) ?: return true
        return public(element) || location != null && packageOf(element.internalName()) == location
    }

    private fun packageOf(owner: String) = owner.substringBeforeLast('/', "")

    /** Resolves every argument into consecutive locals. [owner] pushes what a failure names and returns its descriptor. */
    private fun MethodVisitor.resolve(arguments: List<Argument>, container: Int, first: Int, owner: MethodVisitor.() -> String) {
        arguments.forEachIndexed { index, argument ->
            val dependency = argument.dependency
            visitVarInsn(ALOAD, container)
            if (argument.literal == null) visitLdcInsn(AccessHelpers.literalOf(dependency.type)) else argument.literal.call(this)
            stringOrNull(dependency.name)
            stringOrNull(dependency.qualifier)
            visitInsn(if (dependency.nullable) ICONST_1 else ICONST_0)
            visitInsn(if (dependency.optional) ICONST_1 else ICONST_0)
            val ownerType = owner()
            visitMethodInsn(INVOKESTATIC, CALL_SITES_KT, "resolveAotParameter",
                "($CONTAINER$CLASS$STRING${STRING}ZZ$ownerType)$OBJECT", false)
            argument.unbox?.call(this)
            visitVarInsn(ASTORE, first + index)
        }
    }

    /** Pushes the resolved arguments as their JVM parameter types. */
    private fun MethodVisitor.load(arguments: List<Argument>, first: Int) {
        arguments.forEachIndexed { index, argument ->
            visitVarInsn(ALOAD, first + index)
            val type = argument.jvm
            if (type.sort in Type.BOOLEAN..Type.DOUBLE) {
                visitMethodInsn(INVOKESTATIC, CALL_SITES_KT, "aotUnskip" + type.className.replaceFirstChar(Char::uppercase),
                    "($OBJECT)${type.descriptor}", false)
            } else {
                if (argument.dependency.optional) {
                    visitMethodInsn(INVOKESTATIC, CALL_SITES_KT, "aotUnskip", "($OBJECT)$OBJECT", false)
                }
                visitTypeInsn(CHECKCAST, type.internalName)
            }
        }
    }

    /** Kotlin's default bridges take one bit mask per 32 parameters, set for each that keeps its default, and a null marker. */
    private fun MethodVisitor.masks(arguments: List<Argument>, first: Int, maskOffset: Int = 0) {
        for (mask in 0 until (arguments.size + maskOffset + 31) / 32) {
            visitInsn(ICONST_0)
            arguments.forEachIndexed { index, argument ->
                if (argument.dependency.optional && argument.maskBit / 32 == mask) {
                    visitVarInsn(ALOAD, first + index)
                    visitLdcInsn(1 shl (argument.maskBit % 32))
                    visitMethodInsn(INVOKESTATIC, CALL_SITES_KT, "aotSkipBit", "(${OBJECT}I)I", false)
                    visitInsn(IOR)
                }
            }
        }
        visitInsn(ACONST_NULL)
    }

    private fun writeClass(name: String, interfaces: Array<String>, members: (ClassWriter) -> Unit) {
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        writer.visit(V21, ACC_PUBLIC or ACC_FINAL or ACC_SUPER, name, null, "java/lang/Object", interfaces)
        members(writer)
        writer.visitEnd()
        writeClass(name, writer.toByteArray())
    }

    private fun writeClass(name: String, bytes: ByteArray) {
        output.resolve("$name.class").apply {
            parentFile.mkdirs()
            writeBytes(bytes)
        }
    }

    private fun MethodVisitor.stringOrNull(value: String?) {
        if (value == null) visitInsn(ACONST_NULL) else visitLdcInsn(value)
    }
}
