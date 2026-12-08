package io.github.darkryh.katalyst.scheduler.lifecycle

import io.github.darkryh.katalyst.di.aot.AotPlanAccess
import kotlin.test.AfterTest
import kotlin.test.BeforeTest

/**
 * The whole discovery contract again, with the services' reflection and bytecode work answered by the boot plan the
 * build-side contributor produced for them: invocation, inherited, delegated, internal, suspend and private methods,
 * rejections and their messages, the delegation limit and cycles must behave exactly as in the dynamic path.
 */
class SchedulerInitializerPlannedContractTest : SchedulerInitializerDiscoveryContractTest() {
    @BeforeTest
    fun installPlan() {
        SchedulerPlanSupport.install(
            SchedulerPlanSupport.generate(SchedulerPlanSupport.serviceClasses { it.startsWith("io.github.darkryh.katalyst.scheduler.lifecycle.") }),
        )
    }

    @AfterTest
    fun removePlan() {
        AotPlanAccess.reset()
    }
}
