package io.github.darkryh.katalyst.scheduler.lifecycle

import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.scheduler.extension.requireScheduler
import io.github.darkryh.katalyst.scheduler.job.SchedulerJobHandle
import kotlin.reflect.KFunction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pins the JVM-signature pre-filter and the candidate set for overridden and interface-default
 * members (the inherited, suspend, default-argument and private cases are pinned in
 * [SchedulerInitializerCandidateRulesTest]).
 */
class SchedulerCandidatePrefilterTest {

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
    fun `pre-filter skips a service with nothing that could register jobs`() {
        assertFalse(SchedulerCandidateSignatures.mayHaveCandidates(PlainService::class.java))
        assertEquals(emptySet(), candidateNames(PlainService()))
    }

    @Test
    fun `pre-filter keeps services with job-returning or suspend members, own or inherited`() {
        assertTrue(SchedulerCandidateSignatures.mayHaveCandidates(OverridingService::class.java))
        assertTrue(SchedulerCandidateSignatures.mayHaveCandidates(SuspendJobService::class.java))
        assertTrue(SchedulerCandidateSignatures.mayHaveCandidates(InterfaceDefaultService::class.java))
    }

    @Test
    fun `an overridden member is a single candidate`() {
        assertEquals(setOf("overridable"), candidateNames(OverridingService()))
    }

    @Test
    fun `a suspend member returning another type is ruled out by its generic signature`() {
        assertFalse(SchedulerCandidateSignatures.mayHaveCandidates(SuspendOnlyService::class.java))
        assertEquals(setOf("suspendJob"), candidateNames(SuspendJobService()))
        assertEquals(emptySet(), candidateNames(SuspendOnlyService()))
    }

    @Test
    fun `an interface default member is a candidate`() {
        assertEquals(setOf("defaulted"), candidateNames(InterfaceDefaultService()))
    }
}

private class PlainService : Service {
    fun compute(): Int = 1
}

private open class OverridableBase : Service {
    open fun overridable(): SchedulerJobHandle = requireScheduler().jobs { cron("pf.base", "0 0 3 1 1 ?") {} }
}

private class OverridingService : OverridableBase() {
    override fun overridable(): SchedulerJobHandle = requireScheduler().jobs { cron("pf.over", "0 0 3 1 1 ?") {} }
}

private class SuspendOnlyService : Service {
    suspend fun fetch(): String = "x"
}

private class SuspendJobService : Service {
    suspend fun suspendJob(): SchedulerJobHandle = requireScheduler().jobs { cron("pf.suspend", "0 0 3 1 1 ?") {} }
}

private interface DefaultedJobs : Service {
    fun defaulted(): SchedulerJobHandle = requireScheduler().jobs { cron("pf.default", "0 0 3 1 1 ?") {} }
}

private class InterfaceDefaultService : DefaultedJobs
