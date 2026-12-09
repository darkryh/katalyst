package io.github.darkryh.katalyst.discovery.model

/**
 * Shared vocabulary of the scheduler's bytecode proof ("this method reaches the scheduler DSL within a bounded
 * number of delegating calls inside its own class hierarchy"). The proof itself runs when the application is built,
 * in the scheduler's build-side companion; a boot only reads the methods it recorded in the plan.
 */
object SchedulerBytecode {
    /** How many delegating calls the proof follows before giving up on a candidate. */
    const val MAX_DELEGATION_DEPTH: Int = 3

    /** A JVM method identity: the descriptor is what keeps overloads apart. */
    data class MethodRef(val owner: String, val name: String, val descriptor: String)
}
