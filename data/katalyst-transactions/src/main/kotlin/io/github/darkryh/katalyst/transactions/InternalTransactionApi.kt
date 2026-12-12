package io.github.darkryh.katalyst.transactions

/**
 * Marks transaction internals that are public only because other Katalyst modules call them.
 * This module cannot use `KatalystInternalApi`: `katalyst-core`, which declares it, depends on this one.
 */
@RequiresOptIn(message = "This API is internal to the Katalyst framework and may change without notice.")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
annotation class InternalTransactionApi
