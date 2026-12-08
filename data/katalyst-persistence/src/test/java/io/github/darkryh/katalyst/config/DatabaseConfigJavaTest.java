package io.github.darkryh.katalyst.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DatabaseConfigJavaTest {
    @Test
    void legacyConstructorAndCopyAcceptIdleTimeoutAboveMaxLifetime() {
        DatabaseConfig original = new DatabaseConfig(
            "jdbc:h2:mem:java-config", "org.h2.Driver", "sa", "",
            10, 2, 30_000L, 600_000L, 30_000L, false, "TRANSACTION_REPEATABLE_READ"
        );
        DatabaseConfig copy = original.copy(
            original.getUrl(), original.getDriver(), original.getUsername(), original.getPassword(),
            10, 2, 30_000L, 900_000L, 60_000L, false, original.getTransactionIsolation()
        );
        assertEquals(30_000L, original.getMaxLifetime());
        assertEquals(600_000L, original.getIdleTimeout());
        assertEquals(60_000L, copy.getMaxLifetime());
        assertEquals(900_000L, copy.getIdleTimeout());
        assertEquals("katalyst-pool", copy.getPoolName());
    }
}
