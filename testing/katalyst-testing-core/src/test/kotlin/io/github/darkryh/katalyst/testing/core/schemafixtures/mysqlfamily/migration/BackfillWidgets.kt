package io.github.darkryh.katalyst.testing.core.schemafixtures.mysqlfamily.migration

import io.github.darkryh.katalyst.migrations.KatalystMigration
import io.github.darkryh.katalyst.testing.core.schemafixtures.mysqlfamily.expanded.ExpandedWidgets
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import kotlin.test.assertTrue

class BackfillWidgets : KatalystMigration {
    override val id = "1_backfill_dialect_widgets"

    override fun up() {
        assertTrue(ensureSchema(ExpandedWidgets).any { it.startsWith("ALTER TABLE") && "note" in it })
        assertTrue(ensureSchema(ExpandedWidgets).isEmpty())
        TransactionManager.current().exec("UPDATE dialect_widgets SET note = 'backfilled'")
    }
}
