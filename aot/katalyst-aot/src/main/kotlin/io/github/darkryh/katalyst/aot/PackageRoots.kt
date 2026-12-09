package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TableSwitchInsnNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import org.objectweb.asm.tree.analysis.Analyzer
import org.objectweb.asm.tree.analysis.AnalyzerException
import org.objectweb.asm.tree.analysis.BasicInterpreter
import org.objectweb.asm.tree.analysis.BasicValue

/** Finds a common final literal root set on the successful exits of a directly launched Kotlin block. */
internal object PackageRoots {
    private const val BUILDER = "io/github/darkryh/katalyst/di/KatalystApplicationBuilder"
    private const val BOOTSTRAP = "io/github/darkryh/katalyst/di/KatalystApplicationKt"
    private const val TEST_BUILDER = "io/github/darkryh/katalyst/testing/core/KatalystTestEnvironmentBuilder"
    private const val INTRINSICS = "kotlin/jvm/internal/Intrinsics"
    private const val ARGS = "([Ljava/lang/String;)V"

    /** Null means the selected entry point did not prove a final literal set. */
    fun detect(files: ClassFiles, mainClass: String): List<String>? {
        val owner = files.bytes(mainClass, reuse = true)?.let { parse(ClassReader(it)) } ?: return null
        val main = owner.methods.singleOrNull {
            it.name == "main" && it.desc == ARGS && it.access and (ACC_PUBLIC or ACC_STATIC) == (ACC_PUBLIC or ACC_STATIC)
        } ?: return null
        val entry = launcherBody(owner, main) ?: return null
        val calls = entry.instructions.filterIsInstance<MethodInsnNode>()
        val launch = calls.singleOrNull {
            it.opcode == INVOKESTATIC && it.owner == BOOTSTRAP && when (it.name) {
                "katalystApplication" -> it.desc == "([Ljava/lang/String;Lkotlin/jvm/functions/Function2;)V"
                "katalystApplication\$default" -> it.desc == "([Ljava/lang/String;Lkotlin/jvm/functions/Function2;ILjava/lang/Object;)V"
                else -> false
            }
        } ?: return null
        val constructor = calls.singleOrNull { it.opcode == INVOKESPECIAL && it.name == "<init>" } ?: return null
        if (calls.any { it != launch && it != constructor && !isNullCheck(it) }) return null
        if (entry.instructions.any { it.opcode >= 0 && it !is MethodInsnNode &&
                it.opcode !in setOf(ALOAD, ACONST_NULL, LDC, ICONST_0, ICONST_1, NEW, DUP, CHECKCAST, RETURN) }) return null

        // The block object must be the fresh suspend lambda passed directly to this bootstrap call.
        var block = launch.previous
        if (launch.name.endsWith("\$default")) {
            if (block.opcode != ACONST_NULL || integer(block.previous) != 1) return null
            block = block.previous.previous
        }
        if (block.opcode == CHECKCAST) block = block.previous
        if (block != constructor) return null
        val lambda = files.bytes(constructor.owner.binaryName(), reuse = true)?.let { parse(ClassReader(it)) } ?: return null
        if (lambda.superName != "kotlin/coroutines/jvm/internal/SuspendLambda") return null
        val body = lambda.methods.singleOrNull {
            it.name == "invokeSuspend" && it.desc == "(Ljava/lang/Object;)Ljava/lang/Object;"
        } ?: return null
        if (!singleState(body, lambda.name)) return null

        val receiver = BuilderUse(lambda.name)
        val predecessors = Array(body.instructions.size()) { linkedSetOf<Int>() }
        val analyzer = object : Analyzer<BasicValue>(receiver) {
            override fun newControlFlowEdge(instructionIndex: Int, successorIndex: Int) {
                predecessors[successorIndex].add(instructionIndex)
            }
        }
        val frames = try {
            analyzer.analyze(lambda.name, body)
        } catch (_: AnalyzerException) {
            return null
        }
        if (receiver.escaped) return null

        // On each path, only the last scanPackages assignment matters. Starting at normal
        // returns also excludes the coroutine state machine's error arm.
        val pending = ArrayDeque(body.instructions.withIndex().filter {
            it.value.opcode == ARETURN && frames[it.index] != null
        }.map { it.index })
        val seen = hashSetOf<Int>()
        val views = hashSetOf<List<String>>()
        while (pending.isNotEmpty()) {
            val index = pending.removeFirst()
            if (!seen.add(index)) continue
            val instruction = body.instructions[index]
            when {
                instruction in receiver.writes -> {
                    val literal = readArray(instruction.previous) ?: return null
                    views += DiscoveryRules.roots(literal)
                }
                index == 0 -> views.add(emptyList())
                else -> pending.addAll(predecessors[index])
            }
        }
        return views.singleOrNull()
    }

    private fun launcherBody(owner: ClassNode, main: MethodNode): MethodNode? {
        val code = main.instructions.filter { it.opcode >= 0 }
        val delegate = code.firstOrNull() as? MethodInsnNode ?: return main
        if (delegate.opcode != INVOKESTATIC || delegate.owner != owner.name ||
            delegate.name != "main" || delegate.desc != "()V") return main
        if (code.size != 2 || code.last().opcode != RETURN) return null
        return owner.methods.singleOrNull { it.name == "main" && it.desc == "()V" && it.access and ACC_STATIC != 0 }
    }

    private fun singleState(body: MethodNode, owner: String): Boolean {
        if (body.tryCatchBlocks.isNotEmpty()) return false
        val state = body.instructions.filterIsInstance<TableSwitchInsnNode>().firstOrNull {
            val field = it.previous as? FieldInsnNode
            field?.opcode == GETFIELD && field.owner == owner && field.name == "label"
        } ?: return false
        // Resume states can restore the receiver and other locals through the continuation.
        return state.min == 0 && state.max == 0
    }

    /**
     * Track the receiver loaded from the compiler's create/invokeSuspend hand-off. A helper, nested closure or
     * other instruction that consumes this receiver can change the roots, so inference then needs a declaration.
     */
    private class BuilderUse(private val lambda: String) : BasicInterpreter(ASM9) {
        private val builder = BasicValue(Type.getObjectType(BUILDER))
        val writes = hashSetOf<AbstractInsnNode>()
        var escaped = false
            private set

        override fun unaryOperation(instruction: AbstractInsnNode, value: BasicValue): BasicValue? {
            if (instruction is FieldInsnNode && instruction.opcode == GETFIELD && instruction.owner == lambda &&
                instruction.name == "L\$0" && (instruction.previous as? VarInsnNode)?.let {
                    it.opcode == ALOAD && it.`var` == 0
                } == true) return builder
            if (value == builder && instruction.opcode == CHECKCAST && (instruction as TypeInsnNode).desc == BUILDER) {
                return builder
            }
            if (value == builder) escaped = true
            return super.unaryOperation(instruction, value)
        }

        override fun binaryOperation(instruction: AbstractInsnNode, left: BasicValue, right: BasicValue): BasicValue? {
            if (left == builder || right == builder) escaped = true
            return super.binaryOperation(instruction, left, right)
        }

        override fun ternaryOperation(
            instruction: AbstractInsnNode, first: BasicValue, second: BasicValue, third: BasicValue,
        ): BasicValue? {
            if (first == builder || second == builder || third == builder) escaped = true
            return super.ternaryOperation(instruction, first, second, third)
        }

        override fun naryOperation(instruction: AbstractInsnNode, values: List<BasicValue>): BasicValue? {
            val call = instruction as? MethodInsnNode
            if (call != null && call.opcode == INVOKEVIRTUAL && call.owner == BUILDER && values.firstOrNull() == builder &&
                values.drop(1).none { it == builder }) {
                if (call.name == "scanPackages") writes += instruction
                else if (call.name !in BUILDER_CONFIGURATION) escaped = true
                if (Type.getReturnType(call.desc) == builder.type) return builder
            } else if ((call?.owner == BUILDER && call.name == "scanPackages") ||
                (builder in values && (call == null || !isNullCheck(call)))) {
                escaped = true
            }
            return super.naryOperation(instruction, values)
        }

        override fun merge(first: BasicValue, second: BasicValue): BasicValue {
            if ((first == builder) != (second == builder)) escaped = true
            return super.merge(first, second)
        }

        override fun returnOperation(instruction: AbstractInsnNode, value: BasicValue, expected: BasicValue) {
            if (value == builder) escaped = true
            super.returnOperation(instruction, value, expected)
        }
    }

    private val BUILDER_CONFIGURATION = setOf(
        "engine", "beanEngine", "features", "feature", "database", "schema", "configuration",
    )

    private fun isNullCheck(call: MethodInsnNode): Boolean =
        call.owner == INTRINSICS && call.name in setOf("checkNotNullParameter", "checkNotNullExpressionValue", "checkNotNull")

    /** The experimental test task retains literal coverage inference until per-suite coverage is wired. */
    fun testCoverage(files: ClassFiles): List<String>? {
        val roots = mutableListOf<String>()
        for (name in files.application.flatMap { files.names(it) { true }.toList() }.distinct()) {
            val bytes = files.bytes(name) ?: continue
            val reader = ClassReader(bytes)
            if (!reader.hasRootCallConstant()) continue
            files.rememberBytes(name, bytes)
            for (method in parse(reader).methods) for (call in method.instructions.filterIsInstance<MethodInsnNode>()) {
                val app = call.name == "scanPackages" && call.owner == BUILDER
                val test = call.name == "scan" && call.owner == TEST_BUILDER
                if (!app && !test) continue
                if (test && call.desc != "([Ljava/lang/String;)L$TEST_BUILDER;") return null
                roots += readArray(call.previous) ?: return null
            }
        }
        return DiscoveryRules.roots(roots)
    }

    private val rootCallConstants = listOf("scanPackages", TEST_BUILDER).map { it.toByteArray(Charsets.US_ASCII) }

    private fun ClassReader.hasRootCallConstant(): Boolean = (1 until itemCount).any { index ->
        val item = getItem(index)
        item > 0 && readByte(item - 1) == 1 && rootCallConstants.any { text ->
            readUnsignedShort(item) == text.size && text.indices.all { readByte(item + 2 + it) == text[it].toInt() }
        }
    }

    private fun parse(reader: ClassReader): ClassNode = ClassNode(ASM9).also {
        reader.accept(it, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    }

    private fun readArray(last: AbstractInsnNode): List<String>? {
        val local = (last as? VarInsnNode)?.takeIf { it.opcode == ALOAD }?.`var`
        var cursor: AbstractInsnNode? = if (local != null) last.previous else last
        val elements = mutableMapOf<Int, String>()
        while (cursor?.opcode == AASTORE) {
            val literal = (cursor.previous as? LdcInsnNode)?.cst as? String ?: return null
            val index = integer(cursor.previous.previous) ?: return null
            val array = cursor.previous.previous.previous
            if (local == null && array.opcode != DUP) return null
            if (local != null && (array.opcode != ALOAD || (array as VarInsnNode).`var` != local)) return null
            if (elements.put(index, literal) != null) return null
            cursor = array.previous
        }
        if (local != null) {
            if (cursor !is VarInsnNode || cursor.opcode != ASTORE || cursor.`var` != local) return null
            cursor = cursor.previous
        }
        if (cursor !is TypeInsnNode || cursor.opcode != ANEWARRAY || cursor.desc != "java/lang/String") return null
        val length = integer(cursor.previous) ?: return null
        if (length != elements.size || elements.keys.any { it !in 0 until length }) return null
        return List(length) { elements.getValue(it) }
    }

    private fun integer(node: AbstractInsnNode?): Int? = when (node?.opcode) {
        in ICONST_0..ICONST_5 -> node!!.opcode - ICONST_0
        BIPUSH, SIPUSH -> (node as IntInsnNode).operand
        LDC -> (node as LdcInsnNode).cst as? Int
        else -> null
    }
}
