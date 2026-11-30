package io.github.stream29.feedreader.frontend

import io.github.stream29.feedreader.shared.FeedFacetCount
import io.github.stream29.feedreader.shared.FeedFacetCounts
import io.github.stream29.feedreader.shared.FeedItemSummary
import io.github.stream29.feedreader.shared.FeedQuery
import io.github.stream29.feedreader.shared.FeedSortOrder
import io.github.stream29.feedreader.shared.FeedStatus

// An external same-filename duplicate can exist in both partitions.
internal data class FeedItemKey(val id: String, val status: FeedStatus)

internal val FeedItemSummary.key: FeedItemKey get() = FeedItemKey(id, status)
internal val FeedQuery.keyword: String get() = searchKeyword.trim().lowercase()

internal fun List<FeedItemSummary>.visibleFor(
    query: FeedQuery,
    fullTextMatches: Set<FeedItemKey>?,
): List<FeedItemSummary> {
    val keyword = query.keyword
    val order = when (query.sortOrder) {
        FeedSortOrder.DATE_DESC -> compareByDescending<FeedItemSummary> { it.date }
        FeedSortOrder.DATE_ASC -> compareBy<FeedItemSummary> { it.date.isEmpty() }.thenBy { it.date }
        FeedSortOrder.TITLE_ASC -> compareBy<FeedItemSummary> { it.title.lowercase() }
    }.thenBy { it.id }
    return asSequence().filter { item ->
        item.status == query.status &&
            (query.category == null || query.category.equals(item.category, ignoreCase = true)) &&
            (query.tag == null || item.tags.any { query.tag.equals(it, ignoreCase = true) }) &&
            (query.author == null || query.author.equals(item.author, ignoreCase = true)) &&
            (keyword.isEmpty() || fullTextMatches == null || item.key in fullTextMatches ||
                (listOf(item.title, item.author, item.category, item.excerpt) + item.tags)
                    .any { it.contains(keyword, ignoreCase = true) })
    }.sortedWith(order).toList()
}

internal fun feedFacets(all: List<FeedItemSummary>, visible: List<FeedItemSummary>): FeedFacetCounts {
    val unread = all.count { it.status == FeedStatus.UNREAD }
    return FeedFacetCounts(
        unreadCount = unread,
        archivedCount = all.size - unread,
        categories = facetCounts(visible.map { it.category }),
        tags = facetCounts(visible.flatMap { it.tags.distinct() }),
        authors = facetCounts(visible.map { it.author }),
    )
}

private fun facetCounts(values: List<String>): List<FeedFacetCount> = values.filter(String::isNotBlank)
    .groupingBy { it }.eachCount().map { (name, count) -> FeedFacetCount(name, count) }
    .sortedWith(compareByDescending<FeedFacetCount> { it.count }.thenBy { it.name })
