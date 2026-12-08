package io.github.darkryh.katalyst.aotchecks.launch

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.di.KatalystApplicationBuilder
import io.github.darkryh.katalyst.di.config.ServerConfiguration
import io.github.darkryh.katalyst.di.config.ServerDeploymentConfiguration
import io.github.darkryh.katalyst.di.config.bootstrapKatalystContainer
import io.github.darkryh.katalyst.di.katalystApplication

fun main() = katalystApplication {
    scanPackages("noarg.app")
}

object LastLiteral {
    @JvmStatic
    fun main(args: Array<String>) = katalystApplication(args) {
        scanPackages(*args)
        scanPackages("example.second", "example.first", "example.second")
    }
}

object OtherMain {
    @JvmStatic
    fun main(args: Array<String>) = katalystApplication(args) {
        scanPackages("other.app")
    }
}

object Spread {
    @JvmStatic
    fun main(args: Array<String>) = katalystApplication(args) {
        scanPackages("earlier.app")
        scanPackages(*args)
    }
}

object Conditional {
    @JvmStatic
    fun main(args: Array<String>) = katalystApplication(args) {
        scanPackages("earlier.app")
        if (args.isNotEmpty()) scanPackages("other.app")
    }
}

object OverwrittenConditional {
    @JvmStatic
    fun main(args: Array<String>) = katalystApplication(args) {
        if (args.isNotEmpty()) scanPackages("earlier.left") else scanPackages(*args)
        scanPackages("last.app")
    }
}

object SameAcrossBranches {
    @JvmStatic
    fun main(args: Array<String>) = katalystApplication(args) {
        if (args.isNotEmpty()) scanPackages("same.app", "shared.app")
        else scanPackages("shared.app", "same.app")
    }
}

object Helper {
    @JvmStatic
    fun main(args: Array<String>) = katalystApplication(args) {
        scanPackages("earlier.app")
        helper(this)
    }

    private fun helper(builder: KatalystApplicationBuilder) {
        builder.scanPackages("other.app")
    }
}

object Empty {
    @JvmStatic
    fun main(args: Array<String>) = katalystApplication(args) {
        scanPackages("earlier.app")
        scanPackages()
    }
}

object Omitted {
    @JvmStatic
    fun main(args: Array<String>) = katalystApplication(args) {}
}

object Malformed {
    @JvmStatic
    fun main(args: Array<String>) = katalystApplication(args) {
        scanPackages("broken..app")
    }
}

object BootProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        bootstrapKatalystContainer(
            databaseConfig = DatabaseConfig("jdbc:unused", "unused", "unused", "unused"),
            scanPackages = args,
            serverConfig = ServerConfiguration(deployment = ServerDeploymentConfiguration.createDefault()),
        )
    }
}

object OtherBootProbe {
    @JvmStatic
    fun main(args: Array<String>) = BootProbe.main(args)
}
