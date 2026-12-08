package io.github.darkryh.katalyst.transactions.context

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class TransactionScopeContextTest {
    @Test
    fun `concurrent joined depth updates do not lose increments`() = runBlocking {
        val scope = TransactionScopeContext("tx", null)
        (1..32).map {
            async(Dispatchers.Default) { repeat(10000) { scope.incrementDepth() } }
        }.awaitAll()
        assertEquals(320001, scope.depth)
        (1..32).map {
            async(Dispatchers.Default) { repeat(10000) { scope.decrementDepth() } }
        }.awaitAll()
        assertEquals(1, scope.depth)
    }
}
