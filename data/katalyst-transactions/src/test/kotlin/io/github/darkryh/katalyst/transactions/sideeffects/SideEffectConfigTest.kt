package io.github.darkryh.katalyst.transactions.sideeffects

import io.github.darkryh.katalyst.transactions.context.TransactionEventContext
import io.github.darkryh.katalyst.transactions.hooks.TransactionPhase
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SideEffectConfigTest {
    @Test
    fun `negative side effect limits are rejected`() {
        assertFailsWith<IllegalArgumentException> { SideEffectConfig("effect", timeoutMs = -1) }
    }

    @Test
    fun `blocking side effect that returns late is timed out`() = runBlocking {
        var finished = false
        val effect = object : TransactionalSideEffect<Unit> {
            override val sideEffectId = "blocking"
            override val handlingMode = SideEffectHandlingMode.SYNC_BEFORE_COMMIT
            override suspend fun execute(context: Unit): SideEffectResult {
                Thread.sleep(40)
                finished = true
                return SideEffectResult.Success()
            }
        }
        val adapter = object : TransactionalSideEffectAdapter<Unit>("blocking") {
            override fun getSideEffectsFromContext(context: TransactionEventContext) = listOf(effect)
        }
        adapter.configureSideEffect(SideEffectConfig("blocking", timeoutMs = 10, maxRetries = 1))

        assertFailsWith<TimeoutException> { adapter.onPhase(TransactionPhase.BEFORE_COMMIT, TransactionEventContext()) }
        assertTrue(finished)
    }

    @Test
    fun `async side effects ignore the before commit limit`() = runTest {
        var finished = false
        val effect = object : TransactionalSideEffect<Unit> {
            override val sideEffectId = "async"
            override val handlingMode = SideEffectHandlingMode.ASYNC_AFTER_COMMIT
            override suspend fun execute(context: Unit): SideEffectResult {
                delay(100)
                finished = true
                return SideEffectResult.Success()
            }
        }
        val adapter = object : TransactionalSideEffectAdapter<Unit>("async") {
            override fun getSideEffectsFromContext(context: TransactionEventContext) = listOf(effect)
        }
        adapter.configureSideEffect(SideEffectConfig("async", SideEffectHandlingMode.ASYNC_AFTER_COMMIT, timeoutMs = 10))
        val context = TransactionEventContext()
        adapter.onPhase(TransactionPhase.BEFORE_COMMIT, context)
        adapter.onPhase(TransactionPhase.AFTER_COMMIT, context)
        assertTrue(finished)
    }
}
