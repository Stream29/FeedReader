package io.github.stream29.feedreader.desktop.storage

import io.github.stream29.feedreader.shared.AppPreferences
import io.github.stream29.feedreader.shared.FeedChangeEvent
import io.github.stream29.feedreader.shared.FeedFacetCount
import io.github.stream29.feedreader.shared.FeedFacetCounts
import io.github.stream29.feedreader.shared.FeedItemDetail
import io.github.stream29.feedreader.shared.FeedItemSummary
import io.github.stream29.feedreader.shared.FeedQuery
import io.github.stream29.feedreader.shared.FeedSnapshot
import io.github.stream29.feedreader.shared.FeedSortOrder
import io.github.stream29.feedreader.shared.FeedStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlin.coroutines.coroutineContext

/** Starts indexing on first use. Pass `readOnly = true` to disable article and state mutations. */
class LocalFeedRepository(
    private val feedDir: String,
    stateStore: ReadingStateStore? = null,
    private val readOnly: Boolean = false,
) {
    constructor(feedDir: Path, stateStore: ReadingStateStore? = null, readOnly: Boolean = false) :
        this(feedDir.toString(), stateStore, readOnly)

    private data class IndexedArticle(val stamp: FileStamp, val summary: FeedItemSummary, val searchable: String)

    private val files by lazy { NativeFeedDirectory(feedDir) }
    private val state by lazy { stateStore ?: if (readOnly) null else ReadingStateStore() }
    private val mutex = Mutex()
    private var revision = 0L
    private var index: Map<ArticleLocation, IndexedArticle> = emptyMap()
    private val events = MutableSharedFlow<FeedChangeEvent>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val changes = events.asSharedFlow()

    fun observeChanges(): SharedFlow<FeedChangeEvent> = changes

    /** The RPC snapshot is global. A scoped snapshot counts metadata facets over the query result. */
    suspend fun getFeedSnapshot(): FeedSnapshot = getFeedSnapshot(allItems)

    suspend fun getFeedSnapshot(query: FeedQuery): FeedSnapshot = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureIndex()
            snapshot(query)
        }
    }

    suspend fun searchFeeds(query: FeedQuery): List<FeedItemSummary> = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureIndex()
            matchingArticles(query, progress())
        }
    }

    suspend fun getArticle(id: String): FeedItemDetail = withContext(Dispatchers.IO) {
        requireVisibleArticleId(id)
        mutex.withLock {
            val detail = findArticle(id)
            detail.copy(summary = detail.summary.withProgress(progress()))
        }
    }

    suspend fun setArchived(id: String, archived: Boolean): FeedItemSummary = withContext(Dispatchers.IO) {
        requireVisibleArticleId(id)
        check(!readOnly) { "Feed is read-only" }
        mutex.withLock {
            val readingProgress = progress()
            val moved = files.setArchived(id, archived)
            // A completed move must be reflected even if the caller cancels after the system call.
            if (moved) withContext(NonCancellable) { refresh(onlyIfChanged = false, reparse = false) }
            val target = ArticleLocation(if (archived) FeedStatus.ARCHIVED else FeedStatus.UNREAD, id)
            articleAt(target)?.summary?.withProgress(readingProgress) ?: throw missingArticle(id)
        }
    }

    suspend fun updateReadingProgress(id: String, scrollRatio: Double) = withContext(Dispatchers.IO) {
        requireVisibleArticleId(id)
        check(!readOnly) { "Feed is read-only" }
        mutex.withLock {
            findArticle(id)
            ensureIndex()
            val store = checkNotNull(state)
            withContext(NonCancellable) {
                val before = store.getReadingProgress(id)
                store.updateReadingProgress(id, scrollRatio)
                if (before != store.getReadingProgress(id)) {
                    revision++
                    publish(snapshot(allItems))
                }
            }
        }
    }

    suspend fun getPreferences(): AppPreferences = state?.getPreferences() ?: AppPreferences()

    suspend fun savePreferences(preferences: AppPreferences): AppPreferences {
        check(!readOnly) { "Feed is read-only" }
        return checkNotNull(state).savePreferences(preferences)
    }

    suspend fun refreshIndex(): FeedSnapshot = withContext(Dispatchers.IO) {
        mutex.withLock { checkNotNull(refresh(onlyIfChanged = false, reparse = true)) }
    }

    internal suspend fun refreshIfChanged() = withContext(Dispatchers.IO) {
        mutex.withLock { refresh(onlyIfChanged = true, reparse = false) }
    }

    private suspend fun ensureIndex() {
        if (revision == 0L) refresh(onlyIfChanged = false, reparse = false, notify = false)
    }

    private suspend fun refresh(onlyIfChanged: Boolean, reparse: Boolean, notify: Boolean = true): FeedSnapshot? {
        val stamps = files.scan()
        if (onlyIfChanged && revision != 0L && stamps.size == index.size &&
            stamps.all { (location, stamp) -> index[location]?.stamp == stamp }
        ) return null

        val context = coroutineContext
        val next = buildMap {
            for ((location, stamp) in stamps) {
                context.ensureActive()
                val cached = index[location]
                val entry = if (!reparse && cached?.stamp == stamp) cached else read(location)
                if (entry != null) put(location, entry)
            }
        }
        val progress = progress()
        index = next
        revision++
        return snapshot(allItems, progress).also { if (notify) publish(it) }
    }

    private fun publish(snapshot: FeedSnapshot) {
        events.tryEmit(FeedChangeEvent.SnapshotUpdated(snapshot))
    }

    private fun read(location: ArticleLocation): IndexedArticle? {
        val file = files.read(location) ?: return null
        val detail = MarkdownMetadataParser.parse(location.id, file.markdown, location.status, file.stamp.modifiedEpochMs)
        val s = detail.summary
        val searchable = (listOf(s.title, s.author, s.category, s.excerpt, detail.markdownBody) + s.tags)
            .joinToString("\u0000").lowercase()
        return IndexedArticle(file.stamp, s, searchable)
    }

    private fun articleAt(location: ArticleLocation): FeedItemDetail? {
        // The index is for searching; detail reads always resolve the current file without following links.
        val file = files.read(location) ?: return null
        return MarkdownMetadataParser.parse(location.id, file.markdown, location.status, file.stamp.modifiedEpochMs)
    }

    // A same-name external duplicate is visible in both partitions; the ID-only RPC reads unread first.
    private fun findArticle(id: String): FeedItemDetail =
        articleAt(ArticleLocation(FeedStatus.UNREAD, id))
            ?: articleAt(ArticleLocation(FeedStatus.ARCHIVED, id))
            ?: throw missingArticle(id)

    private suspend fun progress(): Map<String, Double> = state?.progressById().orEmpty()

    private fun FeedItemSummary.withProgress(progress: Map<String, Double>): FeedItemSummary =
        progress[id]?.let { copy(readingProgress = it) } ?: this

    private suspend fun snapshot(query: FeedQuery): FeedSnapshot = snapshot(query, progress())

    private fun snapshot(query: FeedQuery, progress: Map<String, Double>): FeedSnapshot {
        val items = matchingArticles(query, progress)
        val unread = index.keys.count { it.status == FeedStatus.UNREAD }
        return FeedSnapshot(
            files.name,
            items,
            FeedFacetCounts(
                unread, index.size - unread,
                facets(items.map { it.category }),
                facets(items.flatMap { it.tags.distinct() }),
                facets(items.map { it.author }),
            ),
            revision,
        )
    }

    private fun matchingArticles(query: FeedQuery, progress: Map<String, Double>): List<FeedItemSummary> {
        val keyword = query.searchKeyword.trim().lowercase()
        val order = when (query.sortOrder) {
            FeedSortOrder.DATE_DESC -> compareByDescending<FeedItemSummary> { it.date }
            FeedSortOrder.DATE_ASC -> compareBy<FeedItemSummary> { it.date.isEmpty() }.thenBy { it.date }
            FeedSortOrder.TITLE_ASC -> compareBy<FeedItemSummary> { it.title.lowercase() }
        }.thenBy { it.id }.thenBy { it.status }

        return index.values.asSequence().filter { article ->
            val item = article.summary
            (query.status == null || query.status == item.status) &&
                (query.category == null || query.category.equals(item.category, ignoreCase = true)) &&
                (query.author == null || query.author.equals(item.author, ignoreCase = true)) &&
                (query.tag == null || item.tags.any { query.tag.equals(it, ignoreCase = true) }) &&
                (keyword.isEmpty() || article.searchable.contains(keyword))
        }.map { it.summary.withProgress(progress) }.sortedWith(order).toList()
    }

    private fun facets(values: List<String>): List<FeedFacetCount> = values.filter(String::isNotBlank)
        .groupingBy { it }.eachCount().map { (name, count) -> FeedFacetCount(name, count) }
        .sortedWith(compareByDescending<FeedFacetCount> { it.count }.thenBy { it.name })

    private companion object {
        val allItems = FeedQuery(status = null)
    }
}
