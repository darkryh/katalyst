package io.github.darkryh.katalyst.config.spi

import kotlin.test.Test
import kotlin.test.assertFalse

class LaunchValueTest {
    @Test
    fun `string representations omit the override value`() {
        val secret = "secret-override-9a81"
        val override = LaunchValue(secret, "command-line:-P")

        assertFalse(secret in override.toString())
        assertFalse(secret in mapOf("app.secret" to override).toString())
    }
}
