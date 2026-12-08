package io.github.darkryh.katalyst.aot.relink.two.deep

import io.github.darkryh.katalyst.aot.relink.RelinkBase
import io.github.darkryh.katalyst.aot.relink.two.TwoService
import io.github.darkryh.katalyst.core.component.Service

class DeepService(val two: TwoService) : Service
class DeepComponent(val deep: DeepService) : RelinkBase()
