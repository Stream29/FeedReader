package io.github.stream29.feedreader.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class FeedStatus { UNREAD, ARCHIVED }

@Serializable
enum class FeedSortOrder { DATE_DESC, DATE_ASC, TITLE_ASC }

@Serializable
enum class ReaderTheme { SYSTEM, LIGHT, DARK }

@Serializable
enum class LeftToolWindow { ARTICLES, FILTERS }

@Serializable
enum class RightToolWindow { STRUCTURE, DETAILS }

/** [id] is the Markdown filename and stays the same when [status] changes. */
@Serializable
data class FeedItemSummary(
    val id: String,
    val status: FeedStatus,
    val title: String,
    val author: String,
    val date: String,
    val category: String,
    val tags: List<String>,
    val sourceUrl: String?,
    val excerpt: String,
    val wordCount: Int,
    val estimatedMinutes: Int,
    val hasMermaid: Boolean,
    val hasMath: Boolean,
    val readingProgress: Double,
)

/** [markdownBody] excludes the YAML front matter. */
@Serializable
data class FeedItemDetail(
    val summary: FeedItemSummary,
    val markdownBody: String,
    val fileModifiedEpochMs: Long,
)

@Serializable
data class FeedFacetCount(val name: String, val count: Int)

@Serializable
data class FeedFacetCounts(
    val unreadCount: Int,
    val archivedCount: Int,
    val categories: List<FeedFacetCount>,
    val tags: List<FeedFacetCount>,
    val authors: List<FeedFacetCount>,
)

@Serializable
data class FeedSnapshot(
    val feedDirName: String,
    val items: List<FeedItemSummary>,
    val facets: FeedFacetCounts,
    val revision: Long,
)

/** A null [status] includes both unread and archived items. */
@Serializable
data class FeedQuery(
    val status: FeedStatus? = FeedStatus.UNREAD,
    val category: String? = null,
    val tag: String? = null,
    val author: String? = null,
    val searchKeyword: String = "",
    val sortOrder: FeedSortOrder = FeedSortOrder.DATE_DESC,
)

/** A null tool window means its entire sidebar is collapsed. */
@Serializable
data class AppPreferences(
    val theme: ReaderTheme = ReaderTheme.SYSTEM,
    val fontSizePx: Int = 16,
    val leftToolWindow: LeftToolWindow? = LeftToolWindow.ARTICLES,
    val rightToolWindow: RightToolWindow? = RightToolWindow.STRUCTURE,
    val leftPaneWidthDp: Int = 320,
    val rightPaneWidthDp: Int = 240,
)

@Serializable
sealed interface FeedChangeEvent {
    @Serializable
    @SerialName("snapshotUpdated")
    data class SnapshotUpdated(val snapshot: FeedSnapshot) : FeedChangeEvent

    @Serializable
    @SerialName("articleUpdated")
    data class ArticleUpdated(val item: FeedItemSummary) : FeedChangeEvent

    @Serializable
    @SerialName("articleRemoved")
    data class ArticleRemoved(val id: String) : FeedChangeEvent
}
