package io.github.darkryh.katalyst.testing.ktor

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `katalystTestApplication` boots the real environment on the test plan the build linked for this suite (the task
 * runs strict, so a missing plan would fail the boot) and installs the module that plan discovered.
 */
class KatalystTestApplicationPlanBootTest {
    private val fixtures = "io.github.darkryh.katalyst.testing.ktor.planboot"

    @Test
    fun `a module discovered through the test plan serves its route`() {
        katalystTestApplication(configureEnvironment = {
            scan(fixtures)
            disableScheduler()
        }) {
            val response = client.get("/plan-boot")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("booted from a plan", response.bodyAsText())
        }
    }

    @Test
    fun `a boot that names no package discovers no module`() {
        katalystTestApplication(configureEnvironment = { disableScheduler() }) {
            assertEquals(HttpStatusCode.NotFound, client.get("/plan-boot").status)
        }
    }
}
