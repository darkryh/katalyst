package io.github.darkryh.katalyst.aotreadinesstest.invalid

import io.github.darkryh.katalyst.core.lifecycle.ReadinessCheck
import io.github.darkryh.katalyst.core.lifecycle.ReadinessResult

class Outer {
    inner class InvalidCheck : ReadinessCheck {
        override suspend fun check(): ReadinessResult = ReadinessResult.Ready
    }
}
