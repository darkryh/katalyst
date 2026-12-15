package io.github.darkryh.katalyst.transactions.manager

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext

/** Count owners and waiters together so cancellation cannot create two locks for one key. */
internal class TransactionKeys {
    private class Entry {
        val lock = Mutex()
        var users = 0 // Accessed only in compute for this key.
    }

    private object Held : CoroutineContext.Element, CoroutineContext.Key<Held> {
        override val key: CoroutineContext.Key<Held> get() = this
    }

    private val entries = ConcurrentHashMap<String, Entry>()
    internal val size: Int get() = entries.size

    suspend fun <T> run(key: String?, block: suspend () -> T): T {
        if (key == null) return block()
        check(currentCoroutineContext()[Held] == null) { "Cannot acquire another keyed root inside a keyed attempt" }
        val entry = entries.compute(key) { _, old -> (old ?: Entry()).also { it.users++ } }!!
        try {
            return entry.lock.withLock { withContext(Held) { block() } }
        } finally {
            entries.compute(key) { _, current ->
                check(current === entry)
                if (--entry.users == 0) null else entry
            }
        }
    }
}
