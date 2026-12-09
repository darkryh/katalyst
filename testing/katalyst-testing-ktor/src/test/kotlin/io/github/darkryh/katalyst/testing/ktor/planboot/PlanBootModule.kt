package io.github.darkryh.katalyst.testing.ktor.planboot

import io.github.darkryh.katalyst.ktor.KtorModule
import io.ktor.server.application.Application
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing

/** Discovered only by a boot that scans this package; serves a route so the boot is observable over HTTP. */
class PlanBootModule : KtorModule {
    override fun install(application: Application) {
        application.routing {
            get("/plan-boot") { call.respondText("booted from a plan") }
        }
    }
}
