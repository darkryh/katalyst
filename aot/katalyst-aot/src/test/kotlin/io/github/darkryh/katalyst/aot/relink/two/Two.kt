package io.github.darkryh.katalyst.aot.relink.two

import io.github.darkryh.katalyst.aot.relink.RelinkBase
import io.github.darkryh.katalyst.aot.relink.one.OneService
import io.github.darkryh.katalyst.core.component.Service

class TwoService(val one: OneService) : Service
class TwoComponent(val two: TwoService) : RelinkBase()
