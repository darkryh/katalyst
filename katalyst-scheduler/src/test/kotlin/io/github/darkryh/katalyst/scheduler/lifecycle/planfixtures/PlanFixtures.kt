package io.github.darkryh.katalyst.scheduler.lifecycle.planfixtures

import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.di.injection.InjectNamed
import io.github.darkryh.katalyst.scheduler.extension.requireScheduler
import io.github.darkryh.katalyst.scheduler.job.SchedulerJobHandle
import kotlinx.coroutines.yield

class Dependency(val label: String)

/** Public, parameterised, suspending: the shapes a direct call site covers. */
class ParameterisedService : Service {
    private val scheduler = requireScheduler()

    fun plain(): SchedulerJobHandle = scheduler.jobs { cron("plan.public", "0 0 3 1 1 ?") {} }

    fun withDependencies(first: Dependency, @InjectNamed("special") second: Dependency?): SchedulerJobHandle =
        scheduler.jobs { cron("plan.deps.${first.label}.${second?.label}", "0 0 4 1 1 ?") {} }

    suspend fun suspending(): SchedulerJobHandle {
        yield()
        return scheduler.jobs { cron("plan.suspend", "0 0 5 1 1 ?") {} }
    }

    /** A Kotlin default keeps this one on the reflective invoker. */
    fun withDefault(spare: Dependency? = null): SchedulerJobHandle =
        scheduler.jobs { cron("plan.default.${spare?.label}", "0 0 6 1 1 ?") {} }

    fun notAJob(): String = "ignored"
}

abstract class Base : Service {
    protected val scheduler = requireScheduler()

    fun inherited(): SchedulerJobHandle = scheduler.jobs { cron("plan.inherited", "0 0 7 1 1 ?") {} }

    private fun baseHidden(): SchedulerJobHandle = scheduler.jobs { cron("plan.base-hidden", "0 0 8 1 1 ?") {} }
}

class InheritingService : Base() {
    fun own(): SchedulerJobHandle = scheduler.jobs { cron("plan.own", "0 0 9 1 1 ?") {} }
}

/** Overrides and generics: the erased bridge must not become a second candidate. */
abstract class GenericBase<T> : Service {
    protected val scheduler = requireScheduler()

    open fun forValue(value: T): SchedulerJobHandle = scheduler.jobs { cron("plan.generic.base", "0 0 10 1 1 ?") {} }
}

class GenericService : GenericBase<String>() {
    override fun forValue(value: String): SchedulerJobHandle = scheduler.jobs { cron("plan.generic.$value", "0 0 11 1 1 ?") {} }
}

class InternalVisibilityService : Service {
    private val scheduler = requireScheduler()

    internal fun internalJob(): SchedulerJobHandle = scheduler.jobs { cron("plan.internal", "0 0 12 1 1 ?") {} }

    protected fun protectedJob(): SchedulerJobHandle = scheduler.jobs { cron("plan.protected", "0 0 13 1 1 ?") {} }
}

/** Private candidates, one of them a delegate of an accepted public method (not a rejection), one a genuine loss. */
class RejectedService : Service {
    private val scheduler = requireScheduler()

    fun delegating(): SchedulerJobHandle = helper()

    private fun helper(): SchedulerJobHandle = scheduler.jobs { cron("plan.helper", "0 0 14 1 1 ?") {} }

    private fun hidden(): SchedulerJobHandle = scheduler.jobs { cron("plan.hidden", "0 0 15 1 1 ?") {} }

    fun neverSchedules(): SchedulerJobHandle = error("must not be invoked")
}

/** Overloads share a name; the dynamic path leaves their order to reflection, so both log the same job. */
class OverloadedService : Service {
    private val scheduler = requireScheduler()

    fun overloaded(): SchedulerJobHandle = scheduler.jobs { cron("plan.overload", "0 0 16 1 1 ?") {} }

    fun overloaded(label: Dependency): SchedulerJobHandle = scheduler.jobs { cron("plan.overload", "0 0 16 1 1 ?") {} }
}

class OutsideThePlanService : Service {
    private val scheduler = requireScheduler()

    fun outside(): SchedulerJobHandle = scheduler.jobs { cron("plan.outside", "0 0 18 1 1 ?") {} }
}

/** Nothing here can register jobs: the plan still covers the class so the runtime never reflects on it. */
class PlainService : Service {
    fun compute(): Int = 1
}
