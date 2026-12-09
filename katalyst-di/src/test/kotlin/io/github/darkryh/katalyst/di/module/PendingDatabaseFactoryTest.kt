package io.github.darkryh.katalyst.di.module

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.database.DatabaseFactory
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PendingDatabaseFactoryTest {
    private val config = DatabaseConfig(
        url = "jdbc:h2:mem:pending_${UUID.randomUUID()};DB_CLOSE_DELAY=-1", driver = "org.h2.Driver",
        username = "sa", password = "",
    )

    private fun eventually(check: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!check()) {
            check(System.nanoTime() < deadline) { "condition not reached" }
            Thread.sleep(5)
        }
    }

    @Test
    fun `await hands over the pool opened on another thread`() {
        var openedOn: Thread? = null
        val pending = PendingDatabaseFactory(config) { DatabaseFactory.create(it).also { _ -> openedOn = Thread.currentThread() } }
        val factory = pending.await()
        try {
            assertFalse(factory.poolSnapshot().closed)
            assertFalse(openedOn === Thread.currentThread())
            pending.discard()
            assertFalse(factory.poolSnapshot().closed, "a pool that was handed over is never closed by discard")
        } finally {
            factory.close()
        }
    }

    @Test
    fun `await rethrows the failure that stopped the pool from opening`() {
        val failure = IllegalStateException("database unreachable")
        val pending = PendingDatabaseFactory(config) { throw failure }
        assertSame(failure, assertFailsWith<IllegalStateException> { pending.await() })
    }

    @Test
    fun `discard closes a pool that finished opening unclaimed`() {
        val opened = CountDownLatch(1)
        var factory: DatabaseFactory? = null
        val pending = PendingDatabaseFactory(config) { DatabaseFactory.create(it).also { f -> factory = f; opened.countDown() } }
        assertTrue(opened.await(10, TimeUnit.SECONDS))
        eventually { true }
        pending.discard()
        eventually { factory!!.poolSnapshot().closed }
    }

    @Test
    fun `discard does not wait for a pool that is still opening and closes it when it arrives`() {
        val release = CountDownLatch(1)
        var factory: DatabaseFactory? = null
        val pending = PendingDatabaseFactory(config) {
            release.await(10, TimeUnit.SECONDS)
            DatabaseFactory.create(it).also { f -> factory = f }
        }
        pending.discard()
        release.countDown()
        eventually { factory?.poolSnapshot()?.closed == true }
        assertFailsWith<IllegalStateException> { pending.await() }
    }
}
