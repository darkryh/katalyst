package io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.prerequisite

import io.github.darkryh.katalyst.core.persistence.SchemaTable
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.di.lifecycle.StartupHook
import io.github.darkryh.katalyst.migrations.KatalystMigration
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

object MoodPolicyTable : Table("policy_moods"), SchemaTable {
    val mood = registerColumn("mood", object : ColumnType<String>() {
        override fun sqlType() = "mood"
        override fun valueFromDB(value: Any): String = value.toString()
    })
}

class CreateMoodType : KatalystMigration {
    override val id = "1_create_mood_type"

    override fun up() {
        TransactionManager.current().exec("CREATE TYPE mood AS ENUM ('a','b')")
    }
}

class CheckMoodColumn(private val databaseFactory: DatabaseFactory) : StartupHook {
    override suspend fun onStartup() {
        transaction(databaseFactory.database) {
            exec("SELECT mood FROM policy_moods WHERE FALSE /* startup hook */") { rows ->
                check(!rows.next())
            }
        }
    }
}
