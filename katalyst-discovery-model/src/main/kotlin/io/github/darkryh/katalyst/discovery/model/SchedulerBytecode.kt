package io.github.darkryh.katalyst.discovery.model

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * The scheduler's bytecode proof ("this method reaches the scheduler DSL within a bounded number of delegating
 * calls inside its own class hierarchy"), kept as one pure algorithm so that the runtime scheduler (for classes that
 * are not in a plan) and the build-side scheduler contributor cannot disagree about which methods register jobs.
 */
object SchedulerBytecode {
    private val schedulerMethodNames = setOf("jobs", "scheduleCron", "schedule", "scheduleFixedDelay")

    /** How many delegating calls the scan follows before giving up on a candidate. */
    const val MAX_DELEGATION_DEPTH: Int = 3

    /** A JVM method identity: the descriptor is what keeps overloads apart. */
    data class MethodRef(val owner: String, val name: String, val descriptor: String)

    data class Outcome(val valid: Boolean, val visited: Set<MethodRef>)

    /** Facts read from one class file: whether a method calls the scheduler DSL, and every other call target. */
    class MethodFacts(val callsScheduler: Boolean, val calls: List<MethodRef>)

    /** Facts of one class: its superclass and, per `(name, descriptor)`, its methods. */
    class ClassFacts(
        val superName: String?,
        val methods: Map<Pair<String, String>, MethodFacts>,
        val interfaces: List<String> = emptyList(),
    )

    /** Reads a class file once, recording every method's scheduler-DSL call and call targets. */
    fun parse(bytes: ByteArray): ClassFacts {
        var superName: String? = null
        var interfaceNames = emptyList<String>()
        val methods = HashMap<Pair<String, String>, MethodFacts>()
        ClassReader(bytes).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visit(
                    version: Int, access: Int, name: String, signature: String?,
                    superClassName: String?, interfaces: Array<out String>?,
                ) {
                    superName = superClassName
                    interfaceNames = interfaces.orEmpty().toList()
                }

                override fun visitMethod(
                    access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?,
                ): MethodVisitor {
                    var callsScheduler = false
                    val calls = mutableListOf<MethodRef>()
                    return object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitMethodInsn(
                            opcode: Int, owner: String, methodName: String, descriptor: String, isInterface: Boolean,
                        ) {
                            if (methodName in schedulerMethodNames &&
                                (owner.contains("SchedulerService") || owner.contains("ServiceScheduler"))
                            ) {
                                callsScheduler = true
                            } else {
                                calls += MethodRef(owner, methodName, descriptor)
                            }
                        }

                        override fun visitEnd() {
                            methods[name to descriptor] = MethodFacts(callsScheduler, calls)
                        }
                    }
                }
            },
            ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
        )
        return ClassFacts(superName, methods, interfaceNames)
    }

    /**
     * Whether [method] reaches the scheduler within [hierarchy] (internal names of the service class, its
     * superclasses and every interface, plus the declaring class's). [facts] answers class files by internal name;
     * every visited `(owner, name, descriptor)` is recorded in the outcome, which both memoises the walk and makes
     * a cycle terminate.
     */
    fun validate(method: MethodRef, hierarchy: Set<String>, facts: (String) -> ClassFacts?): Outcome {
        val visited = linkedMapOf<MethodRef, Int>()
        val valid = reaches(method, hierarchy, visited, facts, depth = 0)
        return Outcome(valid, visited.keys)
    }

    private fun reaches(
        ref: MethodRef, hierarchy: Set<String>, visited: MutableMap<MethodRef, Int>, facts: (String) -> ClassFacts?, depth: Int,
    ): Boolean {
        if (ref.owner !in hierarchy) return false
        // A shorter path may reach a helper that an earlier path exhausted at the depth limit.
        if ((visited[ref] ?: Int.MAX_VALUE) <= depth) return false
        visited[ref] = depth

        val classFacts = facts(ref.owner) ?: return false
        val body = classFacts.methods[ref.name to ref.descriptor]
        if (body?.callsScheduler == true) return true

        // A call site names the *static* receiver type, which is not necessarily where the body lives. Walking up to
        // the declaring class is resolution, not delegation, so it does not consume depth.
        if (body == null) {
            return (listOfNotNull(classFacts.superName) + classFacts.interfaces).any { parent ->
                reaches(ref.copy(owner = parent), hierarchy, visited, facts, depth)
            }
        }

        if (depth >= MAX_DELEGATION_DEPTH) return false
        return body.calls.filter { it.owner in hierarchy }.any { delegate ->
            reaches(delegate, hierarchy, visited, facts, depth + 1)
        }
    }
}
