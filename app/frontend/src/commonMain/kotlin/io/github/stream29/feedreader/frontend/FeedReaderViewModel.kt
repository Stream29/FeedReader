package io.github.stream29.feedreader.frontend

import io.github.stream29.feedreader.shared.AppPreferences
import io.github.stream29.feedreader.shared.FeedChangeEvent
import io.github.stream29.feedreader.shared.FeedInputValidation
import io.github.stream29.feedreader.shared.FeedItemSummary
import io.github.stream29.feedreader.shared.FeedQuery
import io.github.stream29.feedreader.shared.FeedReaderService
import io.github.stream29.feedreader.shared.FeedSnapshot
import io.github.stream29.feedreader.shared.FeedSortOrder
import io.github.stream29.feedreader.shared.FeedStatus
import io.github.stream29.feedreader.shared.LeftToolWindow
import io.github.stream29.feedreader.shared.RightToolWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

private const val PANE_RESIZE_SAVE_INTERVAL_MS = 250L

/** Call actions on the same UI dispatcher as [scope]. Closing the model cancels only its own work. */
class FeedReaderViewModel internal constructor(
    scope: CoroutineScope,
    openSession: OpenFeedSession,
) {
    constructor(service: FeedReaderService, scope: CoroutineScope) : this(scope, { use -> use(service) })

    private data class ToolWindows(val left: LeftToolWindow?, val right: RightToolWindow?)

    private class Session(val service: FeedReaderService, val scope: CoroutineScope) {
        var revision: Long? = null
        var searchJob: Job? = null
        var detailJob: Job? = null
        var recheckDetail = false
        var progressJob: Job? = null
        val pendingProgress = mutableMapOf<String, Double>()
        val archivingIds = mutableSetOf<String>()
        var preferencesSaveJob: Job? = null
    }

    private val mutableState = MutableStateFlow(FeedReaderUiState())
    val state: StateFlow<FeedReaderUiState> = mutableState.asStateFlow()
    private var ui: FeedReaderUiState
        get() = mutableState.value
        set(value) { mutableState.value = value }

    private var session: Session? = null
    private var allItems = emptyList<FeedItemSummary>()
    private var fullTextMatches: Set<FeedItemKey>? = null
    private var lastLeftToolWindow = LeftToolWindow.ARTICLES
    private var lastRightToolWindow = RightToolWindow.STRUCTURE
    private var preZenToolWindows: ToolWindows? = null
    private val lifetime = scope.launch {
        reconnectFeed(openSession, { connection ->
            ui = ui.copy(connectionState = connection)
        }, ::readSession)
    }

    fun close() {
        lifetime.cancel()
        ui = ui.copy(
            connectionState = FeedConnectionState.Disconnected("连接已关闭"),
            isLoading = false,
            articleLoading = false,
            searchLoading = false,
            isRefreshing = false,
        )
    }

    fun selectStatus(status: FeedStatus) = updateQuery(ui.query.copy(status = status))
    fun selectCategory(category: String?) = updateQuery(ui.query.copy(category = category))
    fun selectTag(tag: String?) = updateQuery(ui.query.copy(tag = tag))
    fun selectAuthor(author: String?) = updateQuery(ui.query.copy(author = author))
    fun updateSearchKeyword(keyword: String) = updateQuery(ui.query.copy(searchKeyword = keyword))
    fun selectSortOrder(sortOrder: FeedSortOrder) = updateQuery(ui.query.copy(sortOrder = sortOrder))
    fun clearFilters() = updateQuery(FeedQuery(status = ui.status, sortOrder = ui.sortOrder))

    fun selectArticle(id: String) {
        if (ui.visibleItems.none { it.id == id }) return
        if (id != ui.selectedId) present(ui.copy(selectedId = id))
        else if (ui.selectedDetail == null) loadSelectedDetail()
    }

    fun selectNextArticle() = moveSelection(1)
    fun selectPreviousArticle() = moveSelection(-1)

    fun toggleArchiveSelected() {
        val item = ui.selectedItem ?: return
        setArchived(item.id, archived = item.status == FeedStatus.UNREAD)
    }

    fun setArchived(id: String, archived: Boolean) {
        val current = sessionOrReportError() ?: return
        if (!current.archivingIds.add(id)) return
        current.scope.launch {
            try {
                reportFailure(if (archived) "归档失败" else "取消归档失败") {
                    current.service.setArchived(id, archived)
                    applySnapshot(current, current.service.getFeedSnapshot())
                }
            } finally {
                current.archivingIds.remove(id)
            }
        }
    }

    fun onReaderScrollProgress(id: String, ratio: Double) {
        if (id != ui.selectedId || !ratio.isFinite()) return
        val current = session ?: return
        current.pendingProgress[id] = FeedInputValidation.normalizeScrollRatio(ratio)
        if (current.progressJob?.isActive == true) return
        current.progressJob = current.scope.launch {
            while (current.pendingProgress.isNotEmpty()) {
                delay(400)
                val batch = current.pendingProgress.toMap()
                current.pendingProgress.clear()
                // Flush already accepted samples even if the user has navigated elsewhere since.
                for ((articleId, progress) in batch) {
                    reportFailure("保存阅读进度失败") { current.service.updateReadingProgress(articleId, progress) }
                }
            }
        }
    }

    fun onReaderHeadings(id: String, headings: List<TocHeading>) {
        if (id == ui.selectedId) ui = ui.copy(headings = headings.toList())
    }

    fun openExternalUrl(url: String) = rpcAction("打开外部链接失败") {
        it.openExternalUrl(FeedInputValidation.requireValidExternalUrl(url))
    }

    fun openSelectedSourceUrl() {
        ui.selectedItem?.sourceUrl?.let(::openExternalUrl)
    }

    fun updatePreferences(preferences: AppPreferences) = updatePreferences { preferences }

    fun updatePreferences(transform: (AppPreferences) -> AppPreferences) =
        updatePreferences(saveDelayMs = 0, transform)

    fun toggleLeftToolWindow(window: LeftToolWindow) = updatePreferences {
        it.copy(leftToolWindow = if (it.leftToolWindow == window) null else window)
    }

    fun collapseLeftSidebar() = updatePreferences { it.copy(leftToolWindow = null) }

    fun toggleLeftSidebar() = updatePreferences {
        it.copy(leftToolWindow = if (it.leftToolWindow == null) lastLeftToolWindow else null)
    }

    fun ensureArticlesToolWindowOpen() = updatePreferences { it.copy(leftToolWindow = LeftToolWindow.ARTICLES) }

    fun toggleRightToolWindow(window: RightToolWindow) = updatePreferences {
        it.copy(rightToolWindow = if (it.rightToolWindow == window) null else window)
    }

    fun collapseRightSidebar() = updatePreferences { it.copy(rightToolWindow = null) }

    fun toggleRightSidebar() = updatePreferences {
        it.copy(rightToolWindow = if (it.rightToolWindow == null) lastRightToolWindow else null)
    }

    fun toggleZenMode() = updatePreferences {
        if (ui.isZenMode) {
            val previous = preZenToolWindows ?: ToolWindows(LeftToolWindow.ARTICLES, null)
            preZenToolWindows = null
            it.copy(leftToolWindow = previous.left, rightToolWindow = previous.right)
        } else {
            preZenToolWindows = ToolWindows(it.leftToolWindow, it.rightToolWindow)
            it.copy(leftToolWindow = null, rightToolWindow = null)
        }
    }

    fun resizeLeftPane(widthDp: Int) = updatePreferences(saveDelayMs = PANE_RESIZE_SAVE_INTERVAL_MS) {
        it.copy(leftPaneWidthDp = widthDp)
    }

    fun resizeRightPane(widthDp: Int) = updatePreferences(saveDelayMs = PANE_RESIZE_SAVE_INTERVAL_MS) {
        it.copy(rightPaneWidthDp = widthDp)
    }

    private fun presentPreferences(preferences: AppPreferences) {
        preferences.leftToolWindow?.let { lastLeftToolWindow = it }
        preferences.rightToolWindow?.let { lastRightToolWindow = it }
        ui = ui.copy(preferences = preferences)
    }

    private fun updatePreferences(saveDelayMs: Long, transform: (AppPreferences) -> AppPreferences) {
        val current = sessionOrReportError() ?: return
        val updated = FeedInputValidation.normalizePreferences(transform(ui.preferences))
        if (updated == ui.preferences) return
        presentPreferences(updated)
        if (current.preferencesSaveJob?.isActive == true) return
        current.preferencesSaveJob = current.scope.launch {
            if (saveDelayMs > 0) delay(saveDelayMs)
            while (true) {
                val submitted = ui.preferences
                var saved: AppPreferences? = null
                reportFailure("保存偏好设置失败") {
                    saved = current.service.savePreferences(submitted)
                    currentCoroutineContext().ensureActive()
                }
                // A slow reply must not undo newer changes made during the write.
                if (ui.preferences == submitted) {
                    saved?.let(::presentPreferences)
                    break
                }
                if (ui.preferences == saved) break
                delay(PANE_RESIZE_SAVE_INTERVAL_MS)
            }
        }
    }

    fun refresh() {
        val current = sessionOrReportError() ?: return
        if (ui.isRefreshing) return
        ui = ui.copy(isRefreshing = true)
        current.scope.launch {
            try {
                reportFailure("刷新订阅失败") { applySnapshot(current, current.service.refreshIndex()) }
            } finally {
                if (session === current) ui = ui.copy(isRefreshing = false)
            }
        }
    }

    fun dismissError() { ui = ui.copy(errorMessage = null) }
    /** Also call when a splitter drag starts. */
    fun onOverlayOpened() { ui = ui.copy(overlayOpenCount = ui.overlayOpenCount + 1) }

    /** Pair with [onOverlayOpened] on dismissal, drag end or drag cancellation. */
    fun onOverlayClosed() { ui = ui.copy(overlayOpenCount = (ui.overlayOpenCount - 1).coerceAtLeast(0)) }

    @OptIn(FlowPreview::class)
    private suspend fun readSession(service: FeedReaderService, onReady: () -> Unit): Unit = coroutineScope {
        // Start observing before fetching the baseline to minimize the subscription gap.
        // Snapshot revisions keep buffered older snapshots from replacing the baseline.
        val events = service.observeChanges().produceIn(this)
        val current = Session(service, this)
        try {
            val (preferences, snapshot) = withTimeout(10_000) {
                service.getPreferences() to service.getFeedSnapshot()
            }
            session = current
            presentPreferences(FeedInputValidation.normalizePreferences(preferences))
            ui = ui.copy(isLoading = false, errorMessage = null)
            applySnapshot(current, snapshot)
            onReady()
            for (event in events) {
                when (event) {
                    is FeedChangeEvent.SnapshotUpdated -> applySnapshot(current, event.snapshot)
                    is FeedChangeEvent.ArticleUpdated -> {
                        val hasSameStatus = allItems.any { it.key == event.item.key }
                        allItems = allItems.filterNot {
                            if (hasSameStatus) it.key == event.item.key else it.id == event.item.id
                        } + event.item
                        itemsChanged()
                    }
                    is FeedChangeEvent.ArticleRemoved -> {
                        allItems = allItems.filterNot { it.id == event.id }
                        itemsChanged()
                    }
                }
            }
        } finally {
            session = null
            coroutineContext.cancelChildren()
            ui = ui.copy(articleLoading = false, searchLoading = false, isRefreshing = false)
        }
    }

    private suspend fun applySnapshot(current: Session, snapshot: FeedSnapshot) {
        currentCoroutineContext().ensureActive()
        if (current.revision?.let { snapshot.revision <= it } == true) return
        current.revision = snapshot.revision
        allItems = snapshot.items
        itemsChanged()
    }

    private fun itemsChanged() {
        val previousId = ui.selectedId
        project()
        scheduleSearch(debounce = false)
        // A snapshot has no per-article body revision; compare the selected Markdown in the background.
        if (ui.selectedId == previousId) loadSelectedDetail(revalidate = true)
    }

    private fun updateQuery(query: FeedQuery) {
        val keywordChanged = query.keyword != ui.query.keyword
        if (keywordChanged) fullTextMatches = null
        project(query)
        if (keywordChanged) scheduleSearch(debounce = true)
    }

    private fun project(query: FeedQuery = ui.query) {
        val items = allItems.visibleFor(query, fullTextMatches)
        val oldIndex = if (query.status == ui.status) ui.visibleItems.indexOfFirst { it.id == ui.selectedId } else 0
        val selected = items.firstOrNull { it.id == ui.selectedId }
            ?: items.takeIf { it.isNotEmpty() }?.let { it[oldIndex.coerceIn(0, it.lastIndex)] }
        present(ui.copy(query = query, visibleItems = items, facets = feedFacets(allItems, items), selectedId = selected?.id))
    }

    private fun present(next: FeedReaderUiState) {
        if (next.selectedId == ui.selectedId) {
            ui = next
            return
        }
        session?.let {
            it.detailJob?.cancel()
            it.detailJob = null
            it.recheckDetail = false
        }
        ui = next.copy(selectedDetail = null, headings = emptyList(), articleLoading = next.selectedId != null && session != null)
        loadSelectedDetail()
    }

    private fun moveSelection(offset: Int) {
        val oldIndex = ui.visibleItems.indexOfFirst { it.id == ui.selectedId }
        ui.visibleItems.getOrNull(oldIndex + offset)?.let { selectArticle(it.id) }
    }

    private fun scheduleSearch(debounce: Boolean) {
        val current = session ?: return
        current.searchJob?.cancel()
        val keyword = ui.query.keyword
        ui = ui.copy(searchLoading = keyword.isNotEmpty())
        if (keyword.isEmpty()) return
        current.searchJob = current.scope.launch {
            if (debounce) delay(180)
            // Cache body matches across both tabs so metadata filters and archive moves stay immediate.
            reportFailure("搜索订阅失败") {
                val matches = current.service.searchFeeds(FeedQuery(status = null, searchKeyword = keyword))
                currentCoroutineContext().ensureActive()
                fullTextMatches = matches.mapTo(mutableSetOf()) { it.key }
            }
            fullTextMatches = fullTextMatches ?: emptySet()
            project()
            ui = ui.copy(searchLoading = false)
        }
    }

    private fun loadSelectedDetail(revalidate: Boolean = false) {
        val id = ui.selectedId ?: return
        val current = session ?: return
        if (current.detailJob?.isActive == true) {
            if (revalidate) current.recheckDetail = true
            return
        }
        if (ui.selectedDetail == null) ui = ui.copy(articleLoading = true)
        current.detailJob = current.scope.launch {
            do {
                current.recheckDetail = false
                reportFailure("加载文章失败") {
                    val detail = current.service.getArticle(id)
                    currentCoroutineContext().ensureActive()
                    if (ui.selectedDetail?.markdownBody != detail.markdownBody) {
                        ui = ui.copy(selectedDetail = detail, headings = emptyList())
                    }
                }
                ui = ui.copy(articleLoading = false)
            } while (current.recheckDetail)
        }
    }

    private fun sessionOrReportError(): Session? {
        val active = session?.takeIf { it.scope.coroutineContext[Job]?.isActive == true }
        if (active == null) ui = ui.copy(errorMessage = "FeedReader 尚未连接")
        return active
    }

    private fun rpcAction(error: String, action: suspend (FeedReaderService) -> Unit) {
        val current = sessionOrReportError() ?: return
        current.scope.launch { reportFailure(error) { action(current.service) } }
    }

    private suspend fun reportFailure(message: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val reason = failure.message?.takeIf(String::isNotBlank)
            ui = ui.copy(errorMessage = if (reason == null) message else "$message：$reason")
        }
    }
}
