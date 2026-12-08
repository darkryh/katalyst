package io.github.darkryh.katalyst.scheduler.lifecycle

import io.github.darkryh.katalyst.di.aot.AotMethodSites
import io.github.darkryh.katalyst.di.aot.aotSkipBit
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.ConcurrentHashMap

/** Generated scheduler dispatch ABI, including the range recorded in the section. */
internal interface SchedulerMethodSites : AotMethodSites {
    val siteCount: Int
}

/** Exact JVM access for a linked member whose signature cannot be referenced directly by generated code. */
internal object SchedulerCallAccess {
    private data class Member(val owner: String, val name: String, val descriptor: String, val static: Boolean)

    private val handles = object : ClassValue<ConcurrentHashMap<Member, MethodHandle>>() {
        override fun computeValue(type: Class<*>) = ConcurrentHashMap<Member, MethodHandle>()
    }

    @JvmStatic
    fun parameterType(receiver: Any, binaryName: String): Class<*> =
        Class.forName(binaryName, false, receiver.javaClass.classLoader)

    @JvmStatic
    fun invokeMember(
        receiver: Any, owner: String, method: String, descriptor: String, static: Boolean, arguments: Array<Any?>,
    ): Any? {
        val handle = handle(receiver.javaClass, Member(owner, method, descriptor, static))
        val actual = ArrayList<Any?>(arguments.size + 1)
        actual += receiver
        actual.addAll(arguments)
        return handle.invokeWithArguments(actual)
    }

    @JvmStatic
    fun unbox(value: Any?, receiver: Any, type: String, descriptor: String): Any? {
        if (value == null || aotSkipBit(value, 1) != 0) return value
        return handle(receiver.javaClass, Member(type, "unbox-impl", "()$descriptor", false)).invoke(value)
    }

    private fun handle(anchor: Class<*>, member: Member): MethodHandle =
        handles.get(anchor).computeIfAbsent(member) {
            val loader = anchor.classLoader
            val owner = Class.forName(member.owner, false, loader)
            val type = MethodType.fromMethodDescriptorString(member.descriptor, loader)
            fun find(lookup: MethodHandles.Lookup): MethodHandle =
                if (member.static) lookup.findStatic(owner, member.name, type)
                else lookup.findVirtual(owner, member.name, type)
            try {
                find(MethodHandles.lookup())
            } catch (_: IllegalAccessException) {
                find(MethodHandles.privateLookupIn(owner, MethodHandles.lookup()))
            }.asFixedArity()
        }
}
