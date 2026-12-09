package io.github.darkryh.katalyst.aot.relink

import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.core.component.Service

// Never executed: classes only, linked from class files by the relink tests.
interface RelinkContract
abstract class RelinkBase : Component
class RelinkRootService : Service, RelinkContract
class RelinkTopComponent(val service: RelinkRootService) : RelinkBase()
