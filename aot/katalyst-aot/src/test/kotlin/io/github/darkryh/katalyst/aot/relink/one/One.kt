package io.github.darkryh.katalyst.aot.relink.one

import io.github.darkryh.katalyst.aot.relink.RelinkBase
import io.github.darkryh.katalyst.aot.relink.RelinkContract
import io.github.darkryh.katalyst.aot.relink.RelinkRootService
import io.github.darkryh.katalyst.core.component.Service

class OneService : Service, RelinkContract
class OneComponent(val root: RelinkRootService, val one: OneService) : RelinkBase()
class OneConsumer(val contract: RelinkContract) : Service
