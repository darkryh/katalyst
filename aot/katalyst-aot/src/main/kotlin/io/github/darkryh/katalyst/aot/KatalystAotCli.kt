package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import java.io.File
import java.io.PrintStream
import java.util.zip.ZipFile
import kotlin.system.exitProcess

/**
 * Command-line entry point of the Katalyst linker, for builds that do not use the Gradle plugin and for the
 * library's own test suites. It runs [KatalystAotCompiler.generate] over exactly the inputs it is given and
 * writes the plan directory; nothing is read from the environment, so equal inputs give equal output.
 *
 * Options may be given as `--name value` or `--name=value`, and a single argument `@file` expands to the
 * arguments listed in that file, one token per line (use it for long class paths).
 *
 * | Option | Meaning |
 * |---|---|
 * | `--mode production|test` | One exact production view for `--main-class`, or a test plan covering `--roots`. |
 * | `--application PATH` | Application class directories or jars, in class path order. Repeatable and path-separated. |
 * | `--classpath PATH` | The ordered runtime class path without the application entries. Repeatable and path-separated. |
 * | `--roots A,B` | Scan roots: the exact production roots, or the test coverage. Repeatable. |
 * | `--derive-roots` | Test mode only: add every package that holds a class in the application entries and in `--packages-of`. |
 * | `--exclude-roots A,B` | With `--derive-roots`: leave these packages and their sub-packages out of the derived coverage, for fixtures that are deliberately unlinkable. They must be disjoint from every covered root. Repeatable. |
 * | `--packages-of PATH` | Extra class directories or jars whose packages `--derive-roots` also covers, for example the module's own main classes when the launch reaches them through a jar. Repeatable and path-separated. |
 * | `--java-feature N` | Java feature version of the launch JVM; defaults to the JVM running the linker. |
 * | `--contributors PATH` | Class path holding the optional-module contributors (build-time only). |
 * | `--main-class NAME` | Production mode only: the JVM entry point whose `scanPackages` is linked. |
 * | `--platform-home DIR` | The JDK whose runtime image supplies platform class facts. |
 * | `--out DIR` | The plan directory to (re)create. |
 * | `--graph FILE` | The graph export to write. |
 */
object KatalystAotCli {
    /** Runs the linker with [args] and exits with the status of [run]. */
    @JvmStatic
    fun main(args: Array<String>) {
        exitProcess(run(args.toList(), System.out, System.err))
    }

    /** Returns 0 on success, 2 for a usage error and 1 when linking fails. */
    fun run(args: List<String>, out: PrintStream = System.out, err: PrintStream = System.err): Int {
        val request = try {
            parse(expand(args))
        } catch (failure: IllegalArgumentException) {
            err.println("katalyst-aot: ${failure.message}")
            return 2
        }
        return try {
            val summary = KatalystAotCompiler.generate(
                request.application, request.classpath, request.javaFeature, request.output, request.graph,
                request.contributors, if (request.test) RootsMode.UNION else RootsMode.SINGLE_VIEW,
                request.roots, request.mainClass, request.platformHome,
            )
            out.println("Katalyst AOT: $summary")
            0
        } catch (failure: Exception) {
            err.println("katalyst-aot: ${failure.message ?: failure.javaClass.name}")
            1
        }
    }

    private class Request(
        val test: Boolean, val application: List<File>, val classpath: List<File>, val roots: List<String>?,
        val javaFeature: Int, val contributors: List<File>, val mainClass: String?, val platformHome: File?,
        val output: File, val graph: File,
    )

    private fun expand(args: List<String>): List<String> = args.flatMap { argument ->
        if (!argument.startsWith("@")) listOf(argument) else {
            val file = File(argument.substring(1))
            require(file.isFile) { "Argument file $file does not exist." }
            file.readLines().filter(String::isNotBlank)
        }
    }

    private fun parse(args: List<String>): Request {
        val values = linkedMapOf<String, MutableList<String>>()
        var derive = false
        var index = 0
        while (index < args.size) {
            val token = args[index++]
            require(token.startsWith("--")) { "Unexpected argument '$token'." }
            val name = token.removePrefix("--").substringBefore('=')
            if (name == "derive-roots") {
                require('=' !in token) { "--derive-roots takes no value." }
                derive = true
                continue
            }
            require(name in OPTIONS) { "Unknown option --$name." }
            val value = if ('=' in token) token.substringAfter('=') else {
                require(index < args.size) { "Option --$name needs a value." }
                args[index++]
            }
            values.getOrPut(name, ::mutableListOf) += value
        }
        fun single(name: String): String? {
            val all = values[name] ?: return null
            require(all.size == 1) { "Option --$name may be given once." }
            return all.single()
        }
        fun paths(name: String): List<File> = values[name].orEmpty().flatMap { it.split(File.pathSeparatorChar) }
            .filter(String::isNotEmpty).map(::File)

        val test = when (val mode = single("mode")) {
            "test" -> true
            "production" -> false
            null -> throw IllegalArgumentException("Option --mode is required (production or test).")
            else -> throw IllegalArgumentException("Unknown mode '$mode'; use production or test.")
        }
        val application = paths("application")
        require(application.isNotEmpty()) { "Option --application is required." }
        val declared = values["roots"]?.flatMap { it.split(',') }?.map(String::trim)?.filter(String::isNotEmpty)
        require(test || !derive) { "--derive-roots is only valid with --mode test." }
        require(derive || "packages-of" !in values) { "--packages-of needs --derive-roots." }
        require(test || single("main-class") != null) { "--main-class is required with --mode production." }
        require(!test || single("main-class") == null) { "--main-class is only valid with --mode production." }
        val excluded = DiscoveryRules.roots(values["exclude-roots"]?.flatMap { it.split(',') }?.map(String::trim)
            ?.filter(String::isNotEmpty).orEmpty())
        require(derive || excluded.isEmpty()) { "--exclude-roots needs --derive-roots." }
        val roots = if (derive) derived(declared.orEmpty(), packagesOf(application + paths("packages-of")), excluded) else declared
        require(!test || !roots.isNullOrEmpty()) { "A test plan needs --roots or --derive-roots with at least one package." }
        return Request(
            test, application, paths("classpath"), roots,
            single("java-feature")?.let { requireNotNull(it.toIntOrNull()) { "--java-feature must be a number." } }
                ?: Runtime.version().feature(),
            paths("contributors"), single("main-class"), single("platform-home")?.let(::File),
            File(requireNotNull(single("out")) { "Option --out is required." }),
            File(requireNotNull(single("graph")) { "Option --graph is required." }),
        )
    }

    /**
     * The roots covering [present] and [declared] packages without [excluded] ones. A root also covers its
     * sub-packages, so an excluded package that lies inside a surviving root cannot be left out; that is reported
     * instead of silently linking the fixture.
     */
    private fun derived(declared: List<String>, present: Set<String>, excluded: List<String>): List<String> {
        fun isExcluded(name: String) = excluded.any { name == it || name.startsWith("$it.") }
        val roots = collapse(DiscoveryRules.roots(declared + present.filterNot(::isExcluded)))
        for (name in present.filter(::isExcluded)) {
            val inside = roots.firstOrNull { name.startsWith("$it.") }
            require(inside == null) {
                "Excluded package $name lies inside covered root $inside; move the fixture to its own top-level package."
            }
        }
        return roots
    }

    /** Removes every root that lies below another root, because a root already covers its sub-packages. */
    private fun collapse(roots: List<String>): List<String> = roots.sorted().fold(mutableListOf<String>()) { kept, root ->
        if (kept.none { root == it || root.startsWith("$it.") }) kept += root
        kept
    }

    /** Every named package that holds a class in [entries]; the default package cannot be a scan root. */
    private fun packagesOf(entries: List<File>): Set<String> = sortedSetOf<String>().also { packages ->
        for (entry in entries) {
            val paths = when {
                entry.isDirectory -> entry.walkTopDown().filter(File::isFile).map { it.relativeTo(entry).invariantSeparatorsPath }
                entry.isFile -> ZipFile(entry).use { zip -> zip.entries().asSequence().filterNot { it.isDirectory }.map { it.name }.toList() }.asSequence()
                else -> emptySequence()
            }
            paths.filter { it.endsWith(".class") && !it.startsWith("META-INF/") && '/' in it }
                .mapTo(packages) { it.substringBeforeLast('/').replace('/', '.') }
        }
    }

    private val OPTIONS = setOf(
        "mode", "application", "classpath", "roots", "packages-of", "exclude-roots", "java-feature", "contributors", "main-class", "platform-home", "out",
        "graph",
    )
}
