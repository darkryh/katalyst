package com.example.libraries

import com.github.benmanes.caffeine.cache.Caffeine
import com.github.benmanes.caffeine.cache.Expiry
import com.ibm.icu.text.PluralRules
import com.ibm.icu.text.SimpleDateFormat
import com.ibm.icu.util.TimeZone
import com.ibm.icu.util.ULocale
import com.maxmind.geoip2.DatabaseReader
import com.rabbitmq.client.impl.Frame
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.time.Duration
import java.util.Date
import java.util.concurrent.atomic.AtomicLong

fun maxmind() = DatabaseReader.Builder(File(System.getenv("GEO_DATABASE"))).build().use { reader ->
    val reply = reader.city(InetAddress.getByName("81.2.69.160"))
    println("${reply.city().name()} ${reply.country().isoCode()} ${reply.location().timeZone()}")
}

private typealias Option = Caffeine<Any, Any>.() -> Unit

/** Builds and uses a cache for each combination of the options that choose a generated class. */
private fun everyCache(): Int {
    fun choice(vararg options: Option): List<Option> = listOf<Option>({}) + options
    val hour = Duration.ofHours(1)
    val choices = listOf(
        choice({ weakKeys() }),
        choice({ weakValues() }, { softValues() }),
        choice({ maximumSize(10) }, { maximumWeight(10).weigher { _: Any, _: Any -> 1 } }),
        choice(
            { expireAfterAccess(hour) }, { expireAfterWrite(hour) }, { expireAfterAccess(hour).expireAfterWrite(hour) },
            { expireAfter(Expiry.creating { _: Any, _: Any -> hour }) },
        ),
        choice({ refreshAfterWrite(Duration.ofMinutes(1)) }),
        choice({ recordStats() }),
        choice({ removalListener { _: Any?, _: Any?, _ -> } }),
    )
    val combinations = choices.fold(listOf(emptyList<Option>())) { all, options ->
        all.flatMap { chosen -> options.map { chosen + it } }
    }
    val failures = combinations.mapNotNull { options ->
        runCatching {
            val builder = Caffeine.newBuilder().executor(Runnable::run)
            options.forEach { it(builder) }
            val cache = builder.build<Any, Any> { "loaded $it" }
            val value = Any()
            cache.put("key", value)
            check(cache.getIfPresent("key") === value && cache.get("other") == "loaded other")
            cache.invalidateAll()
            cache.cleanUp()
        }.exceptionOrNull()
    }
    check(failures.isEmpty()) { "${failures.size} of ${combinations.size} kinds of cache failed, first: ${failures.first().stackTraceToString()}" }
    return combinations.size
}

/** Caffeine picks a generated cache class for each combination of options. */
fun caffeine() {
    val sized = Caffeine.newBuilder().maximumSize(2).recordStats().executor(Runnable::run).build<Int, String>()
    for (i in 1..4) sized.put(i, "v$i")
    sized.cleanUp()
    val now = AtomicLong()
    val timed = Caffeine.newBuilder().ticker(now::get).expireAfterWrite(Duration.ofSeconds(1)).build<String, String>()
    timed.put("k", "v")
    val before = timed.getIfPresent("k")
    now.set(2_000_000_000)
    val weak = Caffeine.newBuilder().weakKeys().recordStats().build<Any, Int>()
    val key = Any()
    weak.put(key, 2)
    println("${everyCache()} kinds of cache")
    println("${sized.estimatedSize()} left, ${sized.stats().evictionCount()} evicted, $before then ${timed.getIfPresent("k")}, weak ${weak.getIfPresent(key)}")
}

fun icu() = listOf("en", "es", "ru").forEach { language ->
    val locale = ULocale(language)
    val date = SimpleDateFormat("d MMMM yyyy", locale).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(0))
    println("$language ${PluralRules.forLocale(locale).select(2.0)} $date")
}

fun rabbitmq() {
    val bytes = ByteArrayOutputStream()
    Frame(3, 7).apply { outputStream.write("cargo".toByteArray()) }.writeTo(DataOutputStream(bytes))
    val frame = Frame.readFrom(DataInputStream(bytes.toByteArray().inputStream())) { 4096 }
    println("${frame.type} ${frame.channel} ${frame.payload.decodeToString()}")
}
