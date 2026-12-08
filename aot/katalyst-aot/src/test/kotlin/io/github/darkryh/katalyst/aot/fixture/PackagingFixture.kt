package io.github.darkryh.katalyst.aot.fixture

import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.di.KatalystApplicationBuilder

// Never executed: the build-time linker recognises the literal scanPackages call in the class file.
@Suppress("unused")
fun packagingFixtureRoots(builder: KatalystApplicationBuilder) {
    builder.scanPackages("io.github.darkryh.katalyst.aot.fixture")
}

class PackagingFixtureA : Service
class PackagingFixtureB(val a: PackagingFixtureA) : Service
class PackagingFixtureDeleted(val a: PackagingFixtureA) : Service
