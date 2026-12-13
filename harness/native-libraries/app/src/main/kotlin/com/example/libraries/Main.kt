package com.example.libraries

import io.github.darkryh.katalyst.config.yaml.enableYamlConfiguration
import io.github.darkryh.katalyst.di.katalystApplication
import io.github.darkryh.katalyst.koin.KoinBeanEngine
import io.github.darkryh.katalyst.ktor.engine.cio.CioServer

private val jobs = mapOf(
    "koog" to ::koog,
    "jackson" to ::jackson,
    "gson" to ::gson,
    "gson-unregistered" to ::unregistered,
    "yaml" to ::yaml,
    "thymeleaf" to ::thymeleaf,
    "maxmind" to ::maxmind,
    "caffeine" to ::caffeine,
    "icu" to ::icu,
    "rabbitmq" to ::rabbitmq,
    "firebase" to ::firebase,
)

/** Each library runs in its own process, so one failure cannot hide or repair another. */
fun main(args: Array<String>) {
    when (val name = args.firstOrNull()) {
        "list" -> jobs.keys.forEach(::println)
        in jobs -> {
            jobs.getValue(name!!)()
            println("PASS $name")
        }
        else -> katalystApplication(args) {
            engine(CioServer)
            beanEngine(KoinBeanEngine)
            features { enableYamlConfiguration() }
            scanPackages("com.example.libraries")
        }
    }
}
