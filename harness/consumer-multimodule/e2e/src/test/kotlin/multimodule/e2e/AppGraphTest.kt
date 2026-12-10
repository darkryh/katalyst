package multimodule.e2e

import multimodule.app.AppService
import io.github.darkryh.katalyst.testing.core.inMemoryDatabaseConfig
import io.github.darkryh.katalyst.testing.core.katalystTestEnvironment
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class AppGraphTest {
    @Test
    fun applicationDependencyLinksByDefault() = runBlocking {
        katalystTestEnvironment {
            database(inMemoryDatabaseConfig())
            scan("multimodule.app", "multimodule.feature", "multimodule.core")
        }.use { env ->
            assertEquals(setOf("e2e"), env.get<AppService>().createAndRead("e2e"))
            println("E2E_UNLINKED_APP_GRAPH_OK")
        }
    }
}
