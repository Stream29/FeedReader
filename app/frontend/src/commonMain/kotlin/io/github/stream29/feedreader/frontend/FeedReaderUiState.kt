package io.github.stream29.feedreader.frontend

import io.github.stream29.feedreader.shared.AppPreferences
import io.github.stream29.feedreader.shared.FeedFacetCounts
import io.github.stream29.feedreader.shared.FeedItemDetail
import io.github.stream29.feedreader.shared.FeedItemSummary
import io.github.stream29.feedreader.shared.FeedQuery
import io.github.stream29.feedreader.shared.FeedStatus
import io.github.stream29.feedreader.shared.LeftToolWindow
import io.github.stream29.feedreader.shared.RightToolWindow
import kotlinx.serialization.Serializable

sealed interface FeedConnectionState {
    data object Connecting : FeedConnectionState
    data object Connected : FeedConnectionState
    data class Disconnected(val reason: String) : FeedConnectionState
}

/** Matches the reader's `headings` event payload. */
@Serializable
data class TocHeading(val id: String, val level: Int, val text: String)

data class FeedReaderUiState(
    val connectionState: FeedConnectionState = FeedConnectionState.Connecting,
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val searchLoading: Boolean = false,
    val errorMessage: String? = null,
    val query: FeedQuery = FeedQuery(),
    val visibleItems: List<FeedItemSummary> = emptyList(),
    val facets: FeedFacetCounts = FeedFacetCounts(0, 0, emptyList(), emptyList(), emptyList()),
    val selectedId: String? = null,
    /** Stable while the Markdown is unchanged. Read live metadata from [selectedItem]. */
    val selectedDetail: FeedItemDetail? = null,
    val articleLoading: Boolean = false,
    val headings: List<TocHeading> = emptyList(),
    val preferences: AppPreferences = AppPreferences(),
    /** Counts open overlays and active splitter drags that block the DOM reader. */
    val overlayOpenCount: Int = 0,
) {
    val status: FeedStatus get() = requireNotNull(query.status)
    val category get() = query.category
    val tag get() = query.tag
    val author get() = query.author
    val searchKeyword get() = query.searchKeyword
    val sortOrder get() = query.sortOrder
    val selectedItem: FeedItemSummary? get() = visibleItems.firstOrNull { it.id == selectedId }
    val leftToolWindow: LeftToolWindow? get() = preferences.leftToolWindow
    val rightToolWindow: RightToolWindow? get() = preferences.rightToolWindow
    val isZenMode: Boolean get() = leftToolWindow == null && rightToolWindow == null
    val isReaderOccluded: Boolean get() = overlayOpenCount > 0
}
