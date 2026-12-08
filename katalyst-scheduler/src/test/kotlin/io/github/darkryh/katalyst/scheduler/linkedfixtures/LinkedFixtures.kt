package io.github.darkryh.katalyst.scheduler.linkedfixtures

import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.di.injection.InjectNamed
import io.github.darkryh.katalyst.scheduler.extension.requireScheduler
import io.github.darkryh.katalyst.scheduler.job.SchedulerJobHandle
import kotlinx.coroutines.yield

interface DefaultJobs : Service {
    val observed: MutableList<String>

    fun ifaceJob(text: String = "default"): SchedulerJobHandle {
        observed += "interface:$text"
        return requireScheduler().jobs {}
    }
}

class BridgeOnlyService(override val observed: MutableList<String>) : DefaultJobs

class WithUnrelatedOverload(override val observed: MutableList<String>) : DefaultJobs {
    fun ifaceJob(value: Int = 42): SchedulerJobHandle {
        observed += "overload:$value"
        return requireScheduler().jobs {}
    }
}

interface AbstractJobs<T> : Service {
    fun job(value: T): SchedulerJobHandle
}

class GenericOverride(private val observed: MutableList<String>) : AbstractJobs<String> {
    override fun job(value: String): SchedulerJobHandle {
        observed += "generic:$value"
        return requireScheduler().jobs {}
    }
}

class JavaChild(private val observed: MutableList<String>) : JavaJobsBase() {
    override fun recordJavaJob() {
        observed += "java"
    }
}

@JvmInline
value class Count(val raw: Int)

@JvmInline
value class Label(val raw: String?)

class ExtensionValueService(private val observed: MutableList<String>) : Service {
    protected suspend fun String.extension(
        @InjectNamed("count") count: Count = Count(5),
        @InjectNamed("label") label: Label = Label("default"),
        nullable: Count? = null,
    ): SchedulerJobHandle {
        yield()
        observed += "extension:$this:${count.raw}:${label.raw}:${nullable?.raw}"
        return requireScheduler().jobs {}
    }
}

class PublicDefaults(private val observed: MutableList<String>) : Service {
    fun register(required: String, first: Int = 23, second: String = "unused"): SchedulerJobHandle {
        observed += "defaults:$required:$first:$second"
        return requireScheduler().jobs {}
    }
}

open class OpenDefaults<T>(protected val observed: MutableList<String>) : Service {
    open fun inherited(value: T? = null): SchedulerJobHandle = requireScheduler().jobs {}
}

class SpecializedDefaults(observed: MutableList<String>) : OpenDefaults<String>(observed) {
    override fun inherited(value: String?): SchedulerJobHandle {
        observed += "inherited:$value"
        return requireScheduler().jobs {}
    }
}

class OrderingService(private val observed: MutableList<String>) : Service {
    fun collide(): SchedulerJobHandle {
        observed += "no args"
        return requireScheduler().jobs { cron("linked.overload", "0 0 16 1 1 ?") {} }
    }

    fun collide(value: String): SchedulerJobHandle {
        observed += "one arg:$value"
        return requireScheduler().jobs { cron("linked.overload", "0 0 16 1 1 ?") {} }
    }
}

class AwaitingFailure(private val observed: MutableList<String>) : Service {
    protected suspend fun aFailAfterYield(count: Count = Count(7)): SchedulerJobHandle {
        yield()
        requireScheduler().jobs {}
        observed += "after yield:${count.raw}"
        error("after suspension")
    }

    fun nextJob(): SchedulerJobHandle {
        observed += "next"
        return requireScheduler().jobs {}
    }
}

@OptIn(kotlinx.coroutines.InternalForInheritanceCoroutinesApi::class)
class SpecificHandle(delegate: SchedulerJobHandle) : SchedulerJobHandle by delegate

class SpecificReturn(private val observed: MutableList<String>) : Service {
    fun aJob(): SpecificHandle {
        observed += "subtype"
        return SpecificHandle(requireScheduler().jobs {})
    }
}

class ManualService(private val id: String, private val observed: MutableList<String>) : Service {
    fun job(): SchedulerJobHandle {
        observed += id
        return requireScheduler().jobs {}
    }
}

class UnlinkedManual(private val observed: MutableList<String>) : Service {
    fun job(): SchedulerJobHandle {
        observed += "unlinked"
        return requireScheduler().jobs {}
    }
}

class Outer {
    class Nested : Service
}

fun localAndAnonymousServices(): List<Service> {
    class Local : Service
    return listOf(Local(), object : Service {})
}
