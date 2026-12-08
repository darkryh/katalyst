package io.github.darkryh.katalyst.scheduler.lifecycle

import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.scheduler.TestSchedulerContainer
import io.github.darkryh.katalyst.scheduler.extension.requireScheduler
import io.github.darkryh.katalyst.scheduler.job.SchedulerJobHandle
import io.github.darkryh.katalyst.scheduler.service.SchedulerService
import kotlin.reflect.KFunction
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins which service members become scheduler CANDIDATES today (before bytecode validation): the
 * return type must be [SchedulerJobHandle]; visibility must not be private; inherited, suspend and
 * non-suspend members all qualify; parameters do not matter at this stage.
 */
class SchedulerInitializerCandidateRulesTest {

    @BeforeTest
    fun setUp() {
        KatalystContainerProvider.set(TestSchedulerContainer(mapOf(SchedulerService::class to SchedulerService())))
    }

    @AfterTest
    fun tearDown() {
        KatalystContainerProvider.reset()
    }

    private fun candidateNames(service: Service): Set<String> {
        val method = SchedulerInitializer::class.java.getDeclaredMethod("discoverCandidateMethods", List::class.java)
        method.isAccessible = true
        val candidates = method.invoke(SchedulerInitializer(), listOf(service)) as List<*>
        return candidates.map { candidate ->
            val field = candidate!!::class.java.getDeclaredField("method").apply { isAccessible = true }
            (field.get(candidate) as KFunction<*>).name
        }.toSet()
    }

    @Test
    fun `only non-private members returning SchedulerJobHandle are candidates`() {
        assertEquals(
            setOf("publicJob", "protectedJob", "suspendJob", "jobWithParameter", "inheritedJob"),
            candidateNames(RuleService()),
        )
    }

    @Test
    fun `members returning anything else are not candidates`() {
        val names = candidateNames(RuleService())
        assertEquals(false, "returnsUnit" in names)
        assertEquals(false, "returnsAny" in names)
    }

    @Test
    fun `private members are not candidates`() {
        assertEquals(false, "privateJob" in candidateNames(RuleService()))
    }
}

private abstract class RuleBase : Service {
    protected val scheduler = requireScheduler()

    fun inheritedJob(): SchedulerJobHandle = scheduler.jobs { cron("rules.inherited", "0 0 3 1 1 ?") {} }
}

private class RuleService : RuleBase() {
    fun publicJob(): SchedulerJobHandle = scheduler.jobs { cron("rules.public", "0 0 3 1 1 ?") {} }

    protected fun protectedJob(): SchedulerJobHandle = scheduler.jobs { cron("rules.protected", "0 0 3 1 1 ?") {} }

    suspend fun suspendJob(): SchedulerJobHandle = scheduler.jobs { cron("rules.suspend", "0 0 3 1 1 ?") {} }

    fun jobWithParameter(delayMinutes: Int = 1): SchedulerJobHandle =
        scheduler.jobs { cron("rules.param.$delayMinutes", "0 0 3 1 1 ?") {} }

    @Suppress("unused")
    private fun privateJob(): SchedulerJobHandle = scheduler.jobs { cron("rules.private", "0 0 3 1 1 ?") {} }

    fun returnsUnit() {
        scheduler.jobs { cron("rules.unit", "0 0 3 1 1 ?") {} }
    }

    fun returnsAny(): Any = scheduler.jobs { cron("rules.any", "0 0 3 1 1 ?") {} }
}
