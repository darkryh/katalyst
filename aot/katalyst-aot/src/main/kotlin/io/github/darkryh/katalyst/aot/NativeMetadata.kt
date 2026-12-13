package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.GenerationManifest
import io.github.darkryh.katalyst.discovery.model.NativeStamp
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import java.io.File
import java.io.OutputStream
import java.net.URLClassLoader
import java.security.DigestOutputStream
import java.security.MessageDigest

/** Build-side verification of the production classpath before GraalVM consumes it. */
object NativeMetadata {
    fun generate(
        entries: List<File>, main: String, javaVersion: Int, coordinates: String, output: File, cache: File,
        rules: List<NativeRule>, report: File, platformHome: File,
    ) {
        report.delete()
        val ordered = NativeRule.canonical(rules)
        require(coordinates.split('/').all { it.isNotBlank() && it != "." && it != ".." && '\\' !in it })
        output.deleteRecursively()
        URLClassLoader(entries.map { it.toURI().toURL() }.toTypedArray(), null).use { loader ->
            val urls = loader.getResources(PlanFormat.RESOURCE).toList()
            check(urls.size == 1) { "Expected one Katalyst production plan on the native classpath, found $urls" }
            check(loader.getResource(NativeStamp.RESOURCE) == null) { "Native classpath already contains a Katalyst stamp" }
            val url = urls.single()
            val generation = GenerationManifest.load(loader, url)
            val plan = generation.data
            check(!plan.testPlan && plan.mainClass == main) { "Native main $main differs from production plan ${plan.mainClass}" }
            check(plan.javaVersion == javaVersion) { "Native launch JDK differs from linked plan" }
            val origin = GenerationManifest.origin(url)
            plan.classpath.verify(entries, origin, javaVersion)
            val linked = ClasspathSeal.link(emptyList(), entries, javaVersion).dependencies
            check(linked == entries) { "Native image requires explicit classpath entries for manifest dependencies" }
            val (payload, failure) = ClasspathSeal.linkedArchive(entries, javaVersion)
            check(failure.isEmpty() && payload == plan.classpath.archive) { "Native class payload differs from linked plan: $failure" }

            val hashes = entries.associateWith(::fingerprint)
            val json = ClassFiles(emptyList(), entries, javaVersion, platformHome.takeIf { ordered.isNotEmpty() }).use { files ->
                val reflection = NativeReflection(files)
                reflection.plan(plan)
                cache.mkdirs()
                val index = NativeIndex()
                for ((entry, hash) in hashes) index.add(files, entry, cache, javaVersion, hash)
                reflection.libraries(index.libraries)
                LogbackReflection(files, reflection, loader::getResourceAsStream).register()
                if (ordered.isNotEmpty()) {
                    val expansion = ReflectionRules(files, index)
                    reflection.merge(expansion.expand(ordered))
                    report.parentFile.mkdirs()
                    report.writeText(expansion.report())
                }
                reflection.json()
            }
            val metadata = output.resolve("META-INF/native-image/$coordinates/reachability-metadata.json")
            metadata.parentFile.mkdirs()
            metadata.writeText(json)
            val stamp = output.resolve(NativeStamp.RESOURCE)
            stamp.parentFile.mkdirs()
            stamp.writeBytes(NativeStamp.create(url.readBytes(), inputs(main, hashes, metadata, ordered)))
        }
    }

    /** Also guard CLI overrides, excluded tasks and changes after verification. */
    fun checkInputs(entries: List<File>, main: String, output: File, rules: List<NativeRule>) {
        val stamp = output.resolve(NativeStamp.RESOURCE)
        val metadata = output.walkTopDown().filter { it.isFile && it != stamp }.singleOrNull()
        check(stamp.isFile && metadata?.name == "reachability-metadata.json") {
            "Missing Katalyst stamp or invalid image metadata. Run katalystNative before nativeCompile."
        }
        URLClassLoader(entries.map { it.toURI().toURL() }.toTypedArray(), null).use { loader ->
            val plan = checkNotNull(loader.getResource(PlanFormat.RESOURCE)) { "Missing Katalyst production plan" }
            val expected = NativeStamp.create(plan.readBytes(), inputs(main, entries.associateWith(::fingerprint), metadata, NativeRule.canonical(rules)))
            check(stamp.readBytes().contentEquals(expected)) {
                "Stale Katalyst native stamp. Run katalystNative with the nativeCompile classpath, main and reflection rules."
            }
        }
    }

    private fun inputs(main: String, hashes: Map<File, ByteArray>, metadata: File, rules: List<NativeRule>): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        for ((entry, hash) in hashes) {
            digest.update(entry.name.encodeToByteArray())
            digest.update(0)
            digest.update(hash)
        }
        digest.update(fingerprint(metadata))
        for (rule in rules) {
            digest.update(rule.toString().encodeToByteArray())
            digest.update(0)
        }
        return digest.digest(main.encodeToByteArray())
    }

    private fun fingerprint(entry: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        if (entry.isFile) {
            entry.inputStream().use { it.copyTo(DigestOutputStream(OutputStream.nullOutputStream(), digest)) }
        } else {
            entry.walkTopDown().filter(File::isFile).sortedBy { it.path }.forEach {
                digest.update(it.relativeTo(entry).invariantSeparatorsPath.encodeToByteArray())
                digest.update(0)
                digest.update(fingerprint(it))
            }
        }
        return digest.digest()
    }
}
