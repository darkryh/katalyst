package multimodule.feature

import io.github.darkryh.katalyst.testing.core.inMemoryDatabaseConfig
import io.github.darkryh.katalyst.testing.core.katalystTestEnvironment
import kotlinx.coroutines.runBlocking

fun main(args: Array<String>) {
    if (args.isNotEmpty()) {
        val resource = args.single()
        val content = FeatureService::class.java.classLoader.getResourceAsStream(resource)
            ?.bufferedReader()?.use { it.readText().trim() }
        check(content == "seed-config") { "Expected to read $resource from the seed-config classpath directory" }
    }

    katalystTestEnvironment {
        database(inMemoryDatabaseConfig())
        scan("multimodule.core", "multimodule.feature")
    }.use { env ->
        runBlocking {
            val feature = env.get<FeatureService>()
            feature.create("seed")
            check(feature.names() == setOf("seed"))
        }
    }
    println("SEED_OK")
}
