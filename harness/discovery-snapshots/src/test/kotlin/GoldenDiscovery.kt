package io.github.darkryh.katalyst.golden

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

internal fun assertDiscoveryGolden(name: String, rendered: String, discoveryOrder: Boolean = true) {
    val actual = if (discoveryOrder) rendered else byMembership(rendered)
    val resource = "/golden/$name.txt"
    val expected = object {}.javaClass.getResourceAsStream(resource)
        ?.bufferedReader()
        ?.use { it.readText() }
        ?.let { if (discoveryOrder) it else byMembership(it) }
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

/**
 * Compares what the linked plan decided with a discovery golden. The golden also records facts only the earlier
 * inspection could produce (constructor visibility, a dependency's requested type, deferral, injection mode and
 * resolvability, graph edges); a plan does not carry them, so they are projected away from the golden first. Every
 * other line must match exactly, including order.
 */
internal fun assertPlannedDiscovery(
    name: String, rendered: String, scopes: Set<String>? = null, discoveryOrder: Boolean = true,
) {
    val actual = sortUnorderedRuns(rendered.lines()).joinToString("\n").let { if (discoveryOrder) it else byMembership(it) }
    val resource = "/golden/$name.txt"
    val golden = object {}.javaClass.getResourceAsStream(resource)?.bufferedReader()?.use { it.readText() }
    val expected = golden?.let { if (scopes == null) it else onlyScopes(it, scopes) }?.let(::projectOntoPlan)?.let { if (discoveryOrder) it else byMembership(it) }
    if (actual == expected) return

    val output = Path.of("build", "discovery-snapshots", "$name.planned.txt")
    Files.createDirectories(output.parent)
    Files.writeString(output, actual)
    Files.writeString(output.resolveSibling("$name.projected.txt"), expected.orEmpty())
    val firstDifference = expected?.lineSequence()?.zip(actual.lineSequence())
        ?.indexOfFirst { (left, right) -> left != right }
        ?.takeIf { it >= 0 }
        ?.plus(1)
    assertEquals(expected, actual, "Planned discovery of $resource differs (first changed line: $firstDifference). Actual: $output")
}

internal fun projectOntoPlan(golden: String): String = golden.lineSequence()
    .filterNot { it.startsWith("    edges=") }
    .map { line ->
        when {
            line.startsWith("    dependency ") ->
                line.replace(Regex(" (requested|deferred|mode|resolvable)=\\S*"), "")
            line.startsWith("  ") && " constructor=" in line ->
                line.replace(Regex(" (visibility|propertyCandidate)=\\S*"), "")
            else -> line
        }
    }.toList().let(::sortUnorderedRuns).joinToString("\n")

/**
 * Well-known properties of a class are injected in no particular order: the earlier discovery listed them in the
 * JVM's reflective order, which varies, and a plan fixes them by name. Runs of such lines (and of the matching
 * validation errors) therefore compare as sets, in name order.
 */
private fun sortUnorderedRuns(lines: List<String>): List<String> {
    fun unordered(line: String) = "source=WELL_KNOWN_PROPERTY" in line || line.startsWith("  WellKnownPropertyError ")
    val result = ArrayList<String>(lines.size)
    var run = ArrayList<String>()
    for (line in lines) {
        if (unordered(line)) run += line else {
            result += run.sorted()
            run = ArrayList()
            result += line
        }
    }
    return result + run.sorted()
}

/** The sections of a concatenated golden whose `roots` line names one of [scopes]. */
private fun onlyScopes(golden: String, scopes: Set<String>): String {
    val header = "# discovery snapshot v1\n"
    return golden.split(header).filter(String::isNotEmpty)
        .filter { section -> section.lineSequence().first { it.startsWith("roots ") }.removePrefix("roots ").trim() in scopes }
        .joinToString("") { header + it }
}

/**
 * The earlier discovery listed classes in the order its class-path index happened to hold them (a hash order); a
 * plan lists them in class-file path order. Where a fixture's golden predates that, only membership is compared:
 * category, table and configuration members, binding nodes, probes and the registration order are sorted. Route
 * install order stays exact because it is a priority, not a discovery order.
 */
private fun byMembership(text: String): String {
    val out = ArrayList<String>()
    var members = ArrayList<String>()
    var nodes = ArrayList<MutableList<String>>()
    var sortable = false
    var inNodes = false
    fun flush() {
        out += members.sorted()
        members = ArrayList()
        out += nodes.sortedBy { it.first() }.flatten()
        nodes = ArrayList()
    }
    for (line in text.lines()) {
        if (line.isNotEmpty() && !line.startsWith(" ")) {
            flush()
            out += line
            inNodes = line == "binding nodes"
            sortable = inNodes || line.startsWith("category ") || line in setOf("tables", "configs", "analyzer probes", "computed order") ||
                line.startsWith("validation ")
        } else if (inNodes && line.startsWith("  ") && !line.startsWith("   ")) {
            nodes += mutableListOf(line)
        } else if (inNodes && nodes.isNotEmpty()) {
            nodes.last() += line
        } else if (sortable) {
            members += line
        } else {
            out += line
        }
    }
    flush()
    return out.joinToString("\n")
}
