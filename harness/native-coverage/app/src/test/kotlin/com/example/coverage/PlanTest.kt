package com.example.coverage

import com.example.model.AccountService
import io.github.darkryh.katalyst.testing.core.inMemoryDatabaseConfig
import io.github.darkryh.katalyst.testing.core.katalystTestEnvironment
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContains

/** Test plans must keep working when the native plugin is applied. */
class PlanTest {
    @Test
    fun `the library module runs on the test plan`() = runBlocking {
        katalystTestEnvironment {
            database(inMemoryDatabaseConfig())
            scan("com.example.model")
        }.use { env -> assertContains(env.get<AccountService>().roundTrip("test@x"), "2.") }
    }
}
