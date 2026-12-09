package io.github.darkryh.katalyst.scheduler.lifecycle

import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.di.aot.AotPlanAccess
import io.github.darkryh.katalyst.di.internal.ServiceRegistry
import io.github.darkryh.katalyst.scheduler.TestSchedulerContainer
import io.github.darkryh.katalyst.scheduler.exception.SchedulerInvocationException
import io.github.darkryh.katalyst.scheduler.extension.requireScheduler
import io.github.darkryh.katalyst.scheduler.job.SchedulerJobHandle
import io.github.darkryh.katalyst.scheduler.service.SchedulerService
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.minutes

class SchedulerInitializerDiscoveryTest {

    private val plan = SchedulerPlanSupport.generate(
        SchedulerPlanSupport.serviceClasses { it.startsWith("io.github.darkryh.katalyst.scheduler.lifecycle.") },
    )

    @BeforeTest
    fun setUp() {
        SchedulerPlanSupport.install(plan)
        KatalystContainerProvider.set(
            TestSchedulerContainer(
                mapOf(
                    SchedulerInjectedConfig::class to SchedulerInjectedConfig("config-value"),
                    SchedulerService::class to SchedulerService(),
                )
            )
        )
        ServiceRegistry.clear()
    }

    @AfterTest
    fun tearDown() {
        AotPlanAccess.reset()
        ServiceRegistry.clear()
        KatalystContainerProvider.reset()
    }

    @Test
    fun `the plan keeps and accepts multiple scheduler methods from the same service`() {
        assertEquals(
            setOf("firstJob", "secondJob"),
            acceptedMethods(MultiJobService::class.java),
            "All scheduler registration methods from the same service should be retained and accepted"
        )
    }

    @Test
    fun `the plan accepts scheduler DSL calls in Kotlin-mangled scheduler method names`() {
        assertEquals(
            setOf("fixedDelayJob"),
            acceptedMethods(MangledMethodService::class.java),
            "The bytecode proof should accept scheduler DSL calls"
        )
    }

    @Test
    fun `runtime ready invocation supports scheduler methods with default parameters`() = runTest {
        val service = DefaultParameterJobService()
        ServiceRegistry.register(service)

        SchedulerInitializer().onReady()

        assertEquals(
            listOf("scheduler.test.default-parameter.60"),
            service.scheduledTaskNames
        )
    }

    @Test
    fun `runtime ready invocation injects scheduler method config parameters`() = runTest {
        val service = ConfigParameterJobService()
        ServiceRegistry.register(service)

        SchedulerInitializer().onReady()

        assertEquals(
            listOf("scheduler.test.config-parameter.config-value"),
            service.scheduledTaskNames
        )
    }

    @Test
    fun `runtime ready invocation fails clearly for required primitive scheduler parameters`() = runTest {
        val service = RequiredPrimitiveJobService()
        ServiceRegistry.register(service)

        val error = assertFailsWith<SchedulerInvocationException> {
            SchedulerInitializer().onReady()
        }

        assertEquals(
            true,
            error.message.orEmpty().contains("intervalSeconds")
        )
    }

    @Test
    fun `runtime ready isolates a failing scheduler method and still registers the rest`() = runTest {
        val service = PartiallyFailingSchedulerService()
        ServiceRegistry.register(service)

        val error = assertFailsWith<SchedulerInvocationException> {
            SchedulerInitializer().onReady()
        }

        assertEquals(true, error.message.orEmpty().contains("1 error"))
        assertEquals(true, error.message.orEmpty().contains("intervalSeconds"))
        assertEquals(
            true,
            service.secondJobRegistered,
            "a later scheduler method must still register after an earlier one throws"
        )
    }

    /** The scheduler methods the plan accepted for [type], as the build-side contributor decided them. */
    private fun acceptedMethods(type: Class<*>): Set<String> =
        plan.decoded.services.single { it.type == type.name }.methods.filter { it.accepted }.map { it.name }.toSet()
}

private class MultiJobService : Service {
    private val scheduler = requireScheduler()

    fun firstJob(): SchedulerJobHandle = scheduler.jobs {
        cron("scheduler.test.first-job", "0 0 * * * ?") {}
    }

    fun secondJob(): SchedulerJobHandle = scheduler.jobs {
        cron("scheduler.test.second-job", "0 0 * * * ?") {}
    }
}

private class MangledMethodService : Service {
    private val scheduler = requireScheduler()

    fun fixedDelayJob(): SchedulerJobHandle = scheduler.jobs {
        fixedDelay("scheduler.test.fixed-delay-job", 1.minutes) {}
    }
}

private class DefaultParameterJobService : Service {
    private val scheduler = requireScheduler()
    val scheduledTaskNames = mutableListOf<String>()

    fun defaultParameterJob(intervalSeconds: Int = 60): SchedulerJobHandle {
        val taskName = "scheduler.test.default-parameter.$intervalSeconds"
        scheduledTaskNames += taskName
        return scheduler.jobs {
            cron(taskName, "0 0 * * * ?") {}
        }
    }
}

private class ConfigParameterJobService : Service {
    private val scheduler = requireScheduler()
    val scheduledTaskNames = mutableListOf<String>()

    fun configParameterJob(config: SchedulerInjectedConfig): SchedulerJobHandle {
        val taskName = "scheduler.test.config-parameter.${config.value}"
        scheduledTaskNames += taskName
        return scheduler.jobs {
            cron(taskName, "0 0 * * * ?") {}
        }
    }
}

private class RequiredPrimitiveJobService : Service {
    private val scheduler = requireScheduler()

    fun requiredPrimitiveJob(intervalSeconds: Int): SchedulerJobHandle {
        return scheduler.jobs {
            cron("scheduler.test.required-primitive.$intervalSeconds", "0 0 * * * ?") {}
        }
    }
}

private class SchedulerInjectedConfig(val value: String)

private class PartiallyFailingSchedulerService : Service {
    private val scheduler = requireScheduler()
    var secondJobRegistered = false

    // Bytecode-valid scheduler candidate (it calls scheduler.jobs {...}, so it survives
    // validateCandidatesByBytecode) that nonetheless fails during invocation because
    // "intervalSeconds" cannot be resolved. Sorted before "secondJob" alphabetically, so it
    // is attempted first and must not prevent "secondJob" from still registering.
    fun failingJob(intervalSeconds: Int): SchedulerJobHandle {
        return scheduler.jobs {
            cron("scheduler.test.failing-job.$intervalSeconds", "0 0 * * * ?") {}
        }
    }

    fun secondJob(): SchedulerJobHandle {
        secondJobRegistered = true
        return scheduler.jobs {
            cron("scheduler.test.second-after-failure", "0 0 * * * ?") {}
        }
    }
}
