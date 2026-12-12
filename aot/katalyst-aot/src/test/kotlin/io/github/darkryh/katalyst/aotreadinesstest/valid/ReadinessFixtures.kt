package io.github.darkryh.katalyst.aotreadinesstest.valid

import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.core.lifecycle.ReadinessCheck
import io.github.darkryh.katalyst.core.lifecycle.ReadinessResult
import io.github.darkryh.katalyst.ktor.builder.katalystReadiness
import io.ktor.server.routing.Route

class Dependency : Component {
    val result = ReadinessResult.Ready
}

class InjectedCheck(private val dependency: Dependency) : ReadinessCheck {
    override suspend fun check(): ReadinessResult = dependency.result
}

object ObjectCheck : ReadinessCheck {
    override suspend fun check(): ReadinessResult = ReadinessResult.Ready
}

fun Route.defaultProbe() = katalystReadiness()

fun Route.customProbe() = katalystReadiness("/probe")
