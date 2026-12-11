package io.github.darkryh.katalyst.aot.relink.one

import io.github.darkryh.katalyst.aot.relink.RelinkBase
import io.github.darkryh.katalyst.aot.relink.RelinkContract
import io.github.darkryh.katalyst.aot.relink.RelinkRootService
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.persistence.SchemaTable
import org.jetbrains.exposed.v1.core.Table

class OneService : Service, RelinkContract
class OneComponent(val root: RelinkRootService, val one: OneService) : RelinkBase()
class OneConsumer(val contract: RelinkContract) : Service

object OneSchemaTable : Table("one_schema_table"), SchemaTable
object OneUnmanagedTable : Table("one_unmanaged_table")
