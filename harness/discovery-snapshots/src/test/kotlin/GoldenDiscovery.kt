package io.github.darkryh.katalyst.golden

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

internal fun assertDiscoveryGolden(name: String, actual: String) {
    val resource = "/golden/$name.txt"
    val expected = object {}.javaClass.getResourceAsStream(resource)
        ?.bufferedReader()
        ?.use { it.readText() }
    if (actual == expected) return

    val output = Path.of("build", "discovery-snapshots", "$name.txt")
    Files.createDirectories(output.parent)
    Files.writeString(output, actual)
    val firstDifference = expected?.lineSequence()?.zip(actual.lineSequence())
        ?.indexOfFirst { (left, right) -> left != right }
        ?.takeIf { it >= 0 }
        ?.plus(1)
    assertEquals(expected, actual, "Discovery snapshot $resource differs (first changed line: $firstDifference). Actual: $output")
}
