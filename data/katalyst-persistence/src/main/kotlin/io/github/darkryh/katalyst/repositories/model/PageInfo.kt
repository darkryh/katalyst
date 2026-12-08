package io.github.darkryh.katalyst.repositories.model

/**
 * Page information for paginated results.
 */
@ConsistentCopyVisibility
data class PageInfo private constructor(
    val limit: Int,
    val offset: Int,
    /** Item count capped at [Int.MAX_VALUE] for callers using the legacy Int API. */
    val total: Int,
    /** Exact item count, including counts outside the Int range. */
    val totalLong: Long,
) {
    /** Creates page metadata with an Int count. */
    constructor(limit: Int, offset: Int, total: Int) : this(limit, offset, total, total.toLong())

    /** Creates page metadata with an exact count and a saturated legacy count. */
    constructor(limit: Int, offset: Int, total: Long) :
        this(limit, offset, total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), total)


    /** Copies page metadata, retaining its exact count when the legacy total is unchanged. */
    fun copy(limit: Int = this.limit, offset: Int = this.offset, total: Int = this.total): PageInfo =
        if (total == this.total) PageInfo(limit, offset, totalLong) else PageInfo(limit, offset, total)

    /**
     * 1-based current page number.
     *
     * A non-positive [limit] cannot express a page size, so the whole result set is
     * treated as a single page rather than dividing by zero (or a negative number).
     */
    val currentPage: Int
        get() = if (limit <= 0) 1 else ((offset.toLong() / limit) + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /**
     * Total number of pages for [total] items at [limit] items per page.
     *
     * A non-positive [limit] is treated as "everything fits on one page": 0 when there
     * are no results, otherwise 1.
     */
    val totalPages: Int
        get() = totalPagesLong.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /** Exact number of pages for [totalLong] items at [limit] items per page. */
    val totalPagesLong: Long
        get() = when {
            totalLong <= 0 -> 0
            limit <= 0 -> 1
            else -> 1 + (totalLong - 1) / limit
        }

    val hasNextPage: Boolean
        get() = limit > 0 && offset.toLong() / limit + 1 < totalPagesLong
}
