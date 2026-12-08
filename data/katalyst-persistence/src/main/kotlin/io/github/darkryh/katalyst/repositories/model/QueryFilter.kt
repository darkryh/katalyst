package io.github.darkryh.katalyst.repositories.model

// ============= Query Support =============

/**
 * Query builder for filtering and pagination.
 */
data class QueryFilter(
    val limit: Int = 50,
    val offset: Int = 0,
    val sortBy: String? = null,
    val sortOrder: SortOrder = SortOrder.ASCENDING
) {
    init {
        require(limit > 0) { "QueryFilter limit must be greater than 0" }
        require(offset >= 0) { "QueryFilter offset must be non-negative" }
    }
}
