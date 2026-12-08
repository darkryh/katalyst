package io.github.darkryh.katalyst.scanner.charfixtures

/**
 * Fixtures for [io.github.darkryh.katalyst.scanner.scanner.ReflectionsTypeScannerCharacterizationTest].
 * Nothing else scans this package, so the set below is stable and countable.
 */
interface CharMarker

class ConcreteCharImpl : CharMarker

abstract class AbstractCharImpl : CharMarker

interface SubCharMarker : CharMarker

object ObjectCharImpl : CharMarker

private class PrivateCharImpl : CharMarker

class CharOuter {
    class NestedCharImpl : CharMarker
    inner class InnerCharImpl : CharMarker
}

/** Produces the anonymous and local classes the scanner must never report. */
object CharFactory {
    fun anonymous(): CharMarker = object : CharMarker {}

    fun local(): CharMarker {
        class LocalCharImpl : CharMarker
        return LocalCharImpl()
    }

    fun privateImpl(): Any = PrivateCharImpl()
}
