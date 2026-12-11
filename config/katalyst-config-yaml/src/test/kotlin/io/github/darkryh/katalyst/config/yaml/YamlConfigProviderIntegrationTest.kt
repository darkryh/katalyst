package io.github.darkryh.katalyst.config.yaml

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class YamlConfigurationSourceIntegrationTest {

    @Test
    fun `provider applies profile loader and environment substitution`() {
        val provider = YamlConfigurationSource(
            profileLoader = YamlProfileLoader(
                profileEnvVar = "KTL_PROFILE_TEST",
                baseConfigFile = "application.yaml",
                environmentReader = { name -> "test".takeIf { name == "KTL_PROFILE_TEST" } }
            )
        )

        assertEquals("jdbc:test://localhost", provider.getString("database.url"))
        assertEquals(5, provider.getInt("database.retries"))
        assertTrue(provider.getBoolean("feature.enabled"))
    }

    @Test
    fun `provider permits configuration without persistence`() {
        val provider = YamlConfigurationSource(
            profileLoader = YamlProfileLoader(baseConfigFile = "application-missing-required.yaml", environmentReader = { null })
        )
        assertTrue(!provider.hasKey("database.url"))
    }
}
