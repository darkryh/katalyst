package katalyst.ditest.persistenceconsumer

import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.database.SqlExecutor
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager

class NeedsPersistence(
    val transactions: DatabaseTransactionManager,
    val factory: DatabaseFactory,
    val sql: SqlExecutor,
) : Component
