package multimodule.app

import multimodule.feature.FeatureService
import io.github.darkryh.katalyst.config.yaml.enableYamlConfiguration
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.di.feature.enableServerTuning
import io.github.darkryh.katalyst.di.katalystApplication
import io.github.darkryh.katalyst.koin.KoinBeanEngine
import io.github.darkryh.katalyst.ktor.builder.katalystRouting
import io.github.darkryh.katalyst.ktor.engine.netty.NettyServer
import io.github.darkryh.katalyst.ktor.extension.ktInject
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

class AppService(private val feature: FeatureService) : Service {
    suspend fun createAndRead(name: String): Set<String> {
        feature.create(name)
        return feature.names()
    }
}

fun Route.readinessRoutes() = katalystRouting {
    get("/ready") {
        val app by call.ktInject<AppService>()
        check("http-ready" in app.createAndRead("http-ready"))
        call.respondText("APP_READY")
    }
}

fun main(args: Array<String>) = katalystApplication(args) {
    engine(NettyServer)
    beanEngine(KoinBeanEngine)
    features {
        enableYamlConfiguration()
        enableServerTuning()
    }
    database { fromConfiguration() }
    scanPackages("multimodule.app", "multimodule.feature", "multimodule.core")
    schema { createMissing() }
}
