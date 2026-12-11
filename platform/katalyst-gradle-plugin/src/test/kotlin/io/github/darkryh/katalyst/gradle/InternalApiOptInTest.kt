package io.github.darkryh.katalyst.gradle

import kotlin.test.Test
import kotlin.test.assertEquals

class InternalApiOptInTest {
    @Test
    fun `consumer compilation warns only at internal calls without opt-in`() {
        val fixture = Fixture.create("internal-api-opt-in")
        fixture.write("settings.gradle.kts", Sources.SETTINGS)
        fixture.write("build.gradle.kts", applicationBuild(testDependencies = false))
        fixture.write("src/main/kotlin/fixture/app/WithoutOptIn.kt", """
            package fixture.app

            import io.github.darkryh.katalyst.core.config.StableConfigProvider
            import io.github.darkryh.katalyst.database.DatabaseFactory

            fun readStableConfig(provider: StableConfigProvider) = Unit
            fun countPoolTimeouts(factory: DatabaseFactory) = factory.connectionTimeoutCount()
        """)
        fixture.write("src/main/kotlin/fixture/app/WithOptIn.kt", """
            package fixture.app

            import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
            import io.github.darkryh.katalyst.core.config.StableConfigProvider

            @OptIn(KatalystInternalApi::class)
            fun readOptedInConfig(provider: StableConfigProvider) = Unit
        """)
        fixture.write("src/main/kotlin/fixture/app/StandalonePool.kt", """
            package fixture.app

            import io.github.darkryh.katalyst.config.DatabaseConfig
            import io.github.darkryh.katalyst.database.DatabaseFactory

            fun usePool(config: DatabaseConfig) {
                val factory = DatabaseFactory.create(config)
                try {
                    val database = factory.database
                    val executor = factory.createSqlExecutor()
                    val snapshot = factory.poolSnapshot()
                    check(!snapshot.closed)
                    println(listOf(database, executor))
                } finally {
                    factory.close()
                }
            }
        """)

        val output = fixture.build("compileKotlin", "--console=plain").output
        val sourceWarnings = output.lineSequence()
            .mapNotNull { Regex("^w: .*?([^/\\\\]+\\.kt):(\\d+):\\d+ (.*)$").matchEntire(it) }
            .map { it.destructured.toList() }
            .filter { (file) -> file.endsWith("OptIn.kt") || file == "StandalonePool.kt" }
            .map { (file, line, message) -> "$file:$line ${message.substringBefore('.')}" }
            .toList()
        assertEquals(
            listOf(
                "WithoutOptIn.kt:6 This API is internal to the Katalyst framework and may change without notice",
                "WithoutOptIn.kt:7 This API is internal to the Katalyst framework and may change without notice",
            ),
            sourceWarnings,
            output,
        )
    }
}
