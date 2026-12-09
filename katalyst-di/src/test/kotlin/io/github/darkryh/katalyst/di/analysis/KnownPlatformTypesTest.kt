package io.github.darkryh.katalyst.di.analysis

import kotlin.test.Test
import kotlin.test.assertEquals

class KnownPlatformTypesTest {
    @Test
    fun `scheduler optional contract when present uses service package`() {
        val scheduler = KnownPlatformTypes.schedulerServiceKClassOrNull()
        if (scheduler != null) {
            assertEquals(
                "io.github.darkryh.katalyst.scheduler.service.SchedulerService",
                scheduler.qualifiedName
            )
        }
    }
}
