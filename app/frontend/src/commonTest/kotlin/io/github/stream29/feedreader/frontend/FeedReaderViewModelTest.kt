package io.github.stream29.feedreader.frontend

import io.github.stream29.feedreader.shared.AppPreferences
import io.github.stream29.feedreader.shared.FeedChangeEvent
import io.github.stream29.feedreader.shared.FeedFacetCount
import io.github.stream29.feedreader.shared.FeedFacetCounts
import io.github.stream29.feedreader.shared.FeedItemDetail
import io.github.stream29.feedreader.shared.FeedItemSummary
import io.github.stream29.feedreader.shared.FeedQuery
import io.github.stream29.feedreader.shared.FeedReaderService
import io.github.stream29.feedreader.shared.FeedSnapshot
import io.github.stream29.feedreader.shared.FeedSortOrder
import io.github.stream29.feedreader.shared.FeedStatus
import io.github.stream29.feedreader.shared.LeftToolWindow
import io.github.stream29.feedreader.shared.ReaderTheme
import io.github.stream29.feedreader.shared.RightToolWindow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FeedReaderViewModelTest {
    @Test
    fun initialLoadFetchesPreferencesAndSelectsFirstUnread() = runTest {
        val backend = FakeService()
        val model = FeedReaderViewModel(backend, backgroundScope)
        assertTrue(model.ui.isLoading)
        assertEquals(FeedConnectionState.Connecting, model.ui.connectionState)
        runCurrent()
        assertEquals(FeedConnectionState.Connected, model.ui.connectionState)
        assertFalse(model.ui.isLoading)
        assertEquals(backend.savedPreferences, model.ui.preferences)
        assertEquals(listOf("a.md", "b.md", "c.md"), model.ui.ids)
        assertEquals("a.md", model.ui.selectedId)
        assertEquals("# Kotlin 协程", model.ui.selectedDetail?.markdownBody)
        assertEquals(listOf("a.md"), backend.articleReads)
        assertEquals(3, model.ui.facets.unreadCount)
        assertEquals(1, model.ui.facets.archivedCount)
    }

    @Test
    fun switchesTabsSortsAndNavigatesWithoutWrapping() = runTest {
        val model = start()
        model.selectStatus(FeedStatus.ARCHIVED)
        runCurrent()
        assertEquals(listOf("d.md"), model.ui.ids)
        assertEquals("d.md", model.ui.selectedDetail?.summary?.id)
        model.selectStatus(FeedStatus.UNREAD)
        model.selectSortOrder(FeedSortOrder.DATE_ASC)
        assertEquals(listOf("c.md", "b.md", "a.md"), model.ui.ids)
        assertEquals("a.md", model.ui.selectedId)
        model.selectNextArticle()
        assertEquals("a.md", model.ui.selectedId)
        model.selectPreviousArticle()
        model.selectPreviousArticle()
        model.selectPreviousArticle()
        runCurrent()
        assertEquals("c.md", model.ui.selectedDetail?.summary?.id)
    }

    @Test
    fun combinesMetadataFacetsAndDebouncedFullBodySearch() = runTest {
        val backend = FakeService()
        val model = start(backend)
        model.selectCategory("工程")
        model.selectTag("KOTLIN")
        model.selectAuthor("Lin")
        assertEquals(listOf("a.md", "b.md"), model.ui.ids)
        model.updateSearchKeyword("old query")
        runCurrent()
        model.updateSearchKeyword("  ONLY IN BODY  ")
        advanceTimeBy(179)
        assertTrue(backend.searches.isEmpty())
        assertTrue(model.ui.searchLoading)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("only in body"), backend.searches.map { it.searchKeyword })
        assertEquals(listOf("b.md"), model.ui.ids)
        assertEquals("b.md", model.ui.selectedId)
        assertEquals(listOf(FeedFacetCount("工程", 1)), model.ui.facets.categories)
        assertEquals(listOf(FeedFacetCount("kotlin", 1)), model.ui.facets.tags)
        assertEquals(listOf(FeedFacetCount("Lin", 1)), model.ui.facets.authors)
        assertEquals(3, model.ui.facets.unreadCount)
        assertFalse(model.ui.searchLoading)
        model.clearFilters()
        assertEquals(listOf("a.md", "b.md", "c.md"), model.ui.ids)
        assertNull(model.ui.author)
        assertEquals("", model.ui.searchKeyword)
    }

    @Test
    fun archiveSelectsNextThenPreviousAndClearsEmptyReader() = runTest {
        val backend = FakeService()
        val model = start(backend)
        model.selectArticle("b.md")
        runCurrent()
        model.onReaderHeadings("b.md", listOf(heading))
        model.toggleArchiveSelected()
        model.toggleArchiveSelected() // Key repeat must not issue a duplicate move while in flight.
        runCurrent()
        assertEquals(listOf("b.md" to true), backend.archiveCalls)
        assertEquals(listOf("a.md", "c.md"), model.ui.ids)
        assertEquals("c.md", model.ui.selectedDetail?.summary?.id)
        assertTrue(model.ui.headings.isEmpty())
        model.toggleArchiveSelected()
        runCurrent()
        assertEquals("a.md", model.ui.selectedDetail?.summary?.id)
        model.toggleArchiveSelected()
        runCurrent()
        assertNull(model.ui.selectedId)
        assertNull(model.ui.selectedDetail)
        assertFalse(model.ui.articleLoading)
        assertEquals(0, model.ui.facets.unreadCount)
        assertEquals(4, model.ui.facets.archivedCount)
    }

    @Test
    fun archivePushBeforeResponseDoesNotAdvanceTwiceAndArchivedTabCanRestore() = runTest {
        val backend = FakeService()
        val model = start(backend)
        val archiveReply = CompletableDeferred<Unit>()
        backend.archiveReply = archiveReply
        model.toggleArchiveSelected()
        runCurrent()
        assertEquals("b.md", model.ui.selectedId)
        archiveReply.complete(Unit)
        runCurrent()
        assertEquals("b.md", model.ui.selectedId)
        model.selectStatus(FeedStatus.ARCHIVED)
        model.selectArticle("a.md")
        runCurrent()
        model.toggleArchiveSelected()
        runCurrent()
        assertEquals(listOf("a.md" to true, "a.md" to false), backend.archiveCalls)
        assertEquals(listOf("d.md"), model.ui.ids)
        assertEquals("d.md", model.ui.selectedDetail?.summary?.id)
        model.selectStatus(FeedStatus.UNREAD)
        assertTrue("a.md" in model.ui.ids)
    }

    @Test
    fun persistsLatestScrollPerWindowAndRejectsLateReaderCallbacks() = runTest {
        val backend = FakeService()
        val model = start(backend)
        model.onReaderScrollProgress("a.md", .1)
        runCurrent()
        advanceTimeBy(150)
        model.onReaderScrollProgress("a.md", .45)
        model.onReaderScrollProgress("b.md", .9)
        model.onReaderScrollProgress("a.md", Double.NaN)
        advanceTimeBy(249)
        assertTrue(backend.progressWrites.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("a.md" to .45), backend.progressWrites)
        model.onReaderScrollProgress("a.md", .62)
        model.selectArticle("b.md")
        model.onReaderScrollProgress("a.md", .99)
        model.onReaderScrollProgress("b.md", 1.5)
        model.onReaderHeadings("a.md", listOf(heading))
        assertTrue(model.ui.headings.isEmpty())
        runCurrent()
        advanceTimeBy(400)
        runCurrent()
        assertEquals(listOf("a.md" to .45, "a.md" to .62, "b.md" to 1.0), backend.progressWrites)
    }

    @Test
    fun liveUpdatesMergeCountsAndPreserveBodyAndTocUntilMarkdownChanges() = runTest {
        val backend = FakeService()
        val model = start(backend)
        model.onReaderHeadings("a.md", listOf(heading))
        val originalDetail = assertNotNull(model.ui.selectedDetail)
        val updated = backend.items.getValue("a.md").summary.copy(readingProgress = .7)
        backend.putSummary(updated)
        backend.emit(FeedChangeEvent.SnapshotUpdated(backend.snapshot()))
        runCurrent()
        assertEquals(.7, model.ui.selectedItem?.readingProgress)
        assertSame(originalDetail, model.ui.selectedDetail)
        assertEquals(listOf(heading), model.ui.headings)
        assertFalse(model.ui.articleLoading)
        backend.emit(FeedChangeEvent.SnapshotUpdated(backend.snapshot().copy(items = emptyList(), revision = 1)))
        runCurrent()
        assertEquals("a.md", model.ui.selectedId)

        val newItem = article("e.md", "2026-11-30", "新文章", "工程", listOf("kotlin"))
        backend.items["e.md"] = newItem
        backend.emit(FeedChangeEvent.ArticleUpdated(newItem.summary))
        runCurrent()
        assertEquals("e.md", model.ui.ids.first())
        assertEquals(4, model.ui.facets.unreadCount)
        assertSame(originalDetail, model.ui.selectedDetail)
        backend.items.remove("e.md")
        backend.emit(FeedChangeEvent.ArticleRemoved("e.md"))
        runCurrent()
        assertEquals(3, model.ui.facets.unreadCount)
        assertSame(originalDetail, model.ui.selectedDetail)

        // A body-only edit has identical summary fields, even in the full-snapshot event.
        backend.items["a.md"] = backend.items.getValue("a.md").copy(markdownBody = "# Updated", fileModifiedEpochMs = 2)
        backend.revision++
        backend.emit(FeedChangeEvent.SnapshotUpdated(backend.snapshot()))
        runCurrent()
        assertEquals("# Updated", model.ui.selectedDetail?.markdownBody)
        assertTrue(model.ui.headings.isEmpty())
        backend.items.remove("a.md")
        backend.emit(FeedChangeEvent.ArticleRemoved("a.md"))
        runCurrent()
        assertEquals("b.md", model.ui.selectedDetail?.summary?.id)
    }

    @Test
    fun aSlowArticleNeverOverwritesNewSelection() = runTest {
        val backend = FakeService()
        val model = start(backend)
        val delayed = CompletableDeferred<Unit>()
        backend.beforeArticle = { if (it == "b.md") delayed.await() }
        model.selectArticle("b.md")
        runCurrent()
        assertTrue(model.ui.articleLoading)
        model.selectArticle("c.md")
        runCurrent()
        delayed.complete(Unit)
        runCurrent()
        assertEquals("c.md", model.ui.selectedDetail?.summary?.id)
        assertFalse(model.ui.articleLoading)
    }

    @Test
    fun opensAllowedLinksAndReportsFailuresWithoutDisconnecting() = runTest {
        val backend = FakeService()
        val model = start(backend)
        model.openSelectedSourceUrl()
        model.openExternalUrl("https://example.com/section")
        model.openExternalUrl("javascript:alert(1)")
        runCurrent()
        assertEquals(listOf("https://example.com/a.md", "https://example.com/section"), backend.openedUrls)
        assertContainsError(model, "HTTP or HTTPS")
        model.dismissError()
        assertNull(model.ui.errorMessage)
        backend.externalFailure = "system launcher unavailable"
        model.openSelectedSourceUrl()
        runCurrent()
        assertContainsError(model, "system launcher unavailable")
        assertEquals(FeedConnectionState.Connected, model.ui.connectionState)
    }

    @Test
    fun preferencesRefreshAndNestedOverlaysUpdateState() = runTest {
        val backend = FakeService()
        val model = start(backend)
        model.updatePreferences { it.copy(theme = ReaderTheme.LIGHT, fontSizePx = 100) }
        model.updatePreferences { it.copy(leftToolWindow = null, rightToolWindow = null) }
        runCurrent()
        assertEquals(AppPreferences(ReaderTheme.LIGHT, 28, leftToolWindow = null, rightToolWindow = null), model.ui.preferences)
        assertEquals(model.ui.preferences, backend.savedPreferences)
        model.onOverlayOpened()
        // A splitter drag shares the same occlusion count as other overlays.
        model.onOverlayOpened()
        model.onOverlayClosed()
        assertEquals(1, model.ui.overlayOpenCount)
        assertTrue(model.ui.isReaderOccluded)
        model.onOverlayClosed()
        model.onOverlayClosed()
        assertEquals(0, model.ui.overlayOpenCount)
        assertFalse(model.ui.isReaderOccluded)
        backend.items.remove("a.md")
        model.refresh()
        assertTrue(model.ui.isRefreshing)
        runCurrent()
        assertFalse(model.ui.isRefreshing)
        assertEquals(1, backend.refreshes)
        assertEquals("b.md", model.ui.selectedId)
    }

    @Test
    fun toolWindowClicksSwitchTabsAndCloseTheActiveTab() = runTest {
        val backend = FakeService()
        val model = start(backend)
        model.toggleLeftToolWindow(LeftToolWindow.FILTERS)
        assertEquals(LeftToolWindow.FILTERS, model.ui.leftToolWindow)
        assertEquals(RightToolWindow.STRUCTURE, model.ui.rightToolWindow)
        model.toggleLeftToolWindow(LeftToolWindow.FILTERS)
        assertNull(model.ui.leftToolWindow)
        model.toggleLeftToolWindow(LeftToolWindow.FILTERS)
        assertEquals(LeftToolWindow.FILTERS, model.ui.leftToolWindow)

        model.toggleRightToolWindow(RightToolWindow.DETAILS)
        assertEquals(RightToolWindow.DETAILS, model.ui.rightToolWindow)
        model.toggleRightToolWindow(RightToolWindow.DETAILS)
        assertNull(model.ui.rightToolWindow)
        model.toggleRightToolWindow(RightToolWindow.DETAILS)
        assertEquals(RightToolWindow.DETAILS, model.ui.rightToolWindow)
        assertEquals(LeftToolWindow.FILTERS, model.ui.leftToolWindow)
        runCurrent()
        assertEquals(model.ui.preferences, backend.savedPreferences)
    }

    @Test
    fun sidebarTogglesRestoreEachRememberedTabIndependently() = runTest {
        val backend = FakeService().apply {
            savedPreferences = AppPreferences(leftToolWindow = LeftToolWindow.FILTERS, rightToolWindow = RightToolWindow.DETAILS)
        }
        val model = start(backend)
        model.toggleLeftSidebar()
        assertNull(model.ui.leftToolWindow)
        assertEquals(RightToolWindow.DETAILS, model.ui.rightToolWindow)
        model.toggleRightSidebar()
        assertNull(model.ui.rightToolWindow)
        model.toggleLeftSidebar()
        assertEquals(LeftToolWindow.FILTERS, model.ui.leftToolWindow)
        assertNull(model.ui.rightToolWindow)
        model.toggleRightSidebar()
        assertEquals(RightToolWindow.DETAILS, model.ui.rightToolWindow)

        model.collapseLeftSidebar()
        model.collapseLeftSidebar()
        assertNull(model.ui.leftToolWindow)
        model.collapseRightSidebar()
        model.collapseRightSidebar()
        assertNull(model.ui.rightToolWindow)
        model.toggleLeftSidebar()
        model.toggleRightSidebar()
        assertEquals(LeftToolWindow.FILTERS, model.ui.leftToolWindow)
        assertEquals(RightToolWindow.DETAILS, model.ui.rightToolWindow)
    }

    @Test
    fun coldStartWithCollapsedPanesUsesDefaultTabsForSidebarToggles() = runTest {
        val model = start(FakeService().apply {
            savedPreferences = AppPreferences(leftToolWindow = null, rightToolWindow = null)
        })
        model.toggleLeftSidebar()
        assertEquals(LeftToolWindow.ARTICLES, model.ui.leftToolWindow)
        assertNull(model.ui.rightToolWindow)
        model.toggleRightSidebar()
        assertEquals(RightToolWindow.STRUCTURE, model.ui.rightToolWindow)
    }

    @Test
    fun zenModeHidesBothPanesAndRestoresTheExactPreviousPair() = runTest {
        val backend = FakeService()
        val model = start(backend)
        model.toggleLeftToolWindow(LeftToolWindow.FILTERS)
        model.toggleRightToolWindow(RightToolWindow.DETAILS)
        model.toggleZenMode()
        assertTrue(model.ui.isZenMode)
        runCurrent()
        assertNull(backend.savedPreferences.leftToolWindow)
        assertNull(backend.savedPreferences.rightToolWindow)
        model.toggleZenMode()
        assertFalse(model.ui.isZenMode)
        assertEquals(LeftToolWindow.FILTERS, model.ui.leftToolWindow)
        assertEquals(RightToolWindow.DETAILS, model.ui.rightToolWindow)

        model.collapseLeftSidebar()
        model.toggleZenMode()
        assertTrue(model.ui.isZenMode)
        model.toggleZenMode()
        assertNull(model.ui.leftToolWindow)
        assertEquals(RightToolWindow.DETAILS, model.ui.rightToolWindow)
        runCurrent()
        assertEquals(model.ui.preferences, backend.savedPreferences)
    }

    @Test
    fun zenModeWithoutARestorePairOnlyOpensArticles() = runTest {
        val model = start(FakeService().apply {
            savedPreferences = AppPreferences(leftToolWindow = null, rightToolWindow = null)
        })
        assertTrue(model.ui.isZenMode)
        model.toggleZenMode()
        assertEquals(LeftToolWindow.ARTICLES, model.ui.leftToolWindow)
        assertNull(model.ui.rightToolWindow)
    }

    @Test
    fun searchOpensArticlesFromFiltersOrCollapsedWithoutChangingTheRightPane() = runTest {
        val model = start()
        model.toggleRightToolWindow(RightToolWindow.DETAILS)
        model.toggleLeftToolWindow(LeftToolWindow.FILTERS)
        model.ensureArticlesToolWindowOpen()
        assertEquals(LeftToolWindow.ARTICLES, model.ui.leftToolWindow)
        model.collapseLeftSidebar()
        model.ensureArticlesToolWindowOpen()
        model.ensureArticlesToolWindowOpen()
        assertEquals(LeftToolWindow.ARTICLES, model.ui.leftToolWindow)
        assertEquals(RightToolWindow.DETAILS, model.ui.rightToolWindow)
    }

    @Test
    fun resizingClampsImmediatelyAndPersistsTheLatestWidthsInOneWrite() = runTest {
        val backend = FakeService()
        val model = start(backend)
        model.resizeLeftPane(900)
        model.resizeRightPane(1)
        assertEquals(520, model.ui.preferences.leftPaneWidthDp)
        assertEquals(180, model.ui.preferences.rightPaneWidthDp)
        runCurrent()
        advanceTimeBy(100)
        model.resizeLeftPane(400)
        model.resizeRightPane(360)
        model.toggleRightToolWindow(RightToolWindow.DETAILS)
        assertEquals(400, model.ui.preferences.leftPaneWidthDp)
        assertEquals(360, model.ui.preferences.rightPaneWidthDp)
        advanceTimeBy(149)
        assertTrue(backend.preferenceWrites.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(model.ui.preferences), backend.preferenceWrites)
        assertEquals(RightToolWindow.DETAILS, backend.savedPreferences.rightToolWindow)
    }

    @Test
    fun aSlowPreferenceSaveDoesNotRevertNewLayoutOrDropTheLatestWidths() = runTest {
        val backend = FakeService()
        val model = start(backend)
        val saveReply = CompletableDeferred<Unit>()
        backend.beforePreferenceSave = { saveReply.await() }
        model.toggleLeftToolWindow(LeftToolWindow.FILTERS)
        runCurrent()
        assertEquals(LeftToolWindow.FILTERS, backend.preferenceWrites.single().leftToolWindow)
        model.ensureArticlesToolWindowOpen()
        model.resizeLeftPane(490)
        runCurrent()
        assertEquals(1, backend.preferenceWrites.size)
        saveReply.complete(Unit)
        runCurrent()
        assertEquals(LeftToolWindow.ARTICLES, model.ui.leftToolWindow)
        assertEquals(490, model.ui.preferences.leftPaneWidthDp)
        advanceTimeBy(250)
        runCurrent()
        assertEquals(2, backend.preferenceWrites.size)
        assertEquals(model.ui.preferences, backend.savedPreferences)
    }

    @Test
    fun reconnectBacksOffThenReloadsAndResubscribesEvenIfRevisionRestarts() = runTest {
        val firstStream = Channel<FeedChangeEvent>()
        val secondStream = Channel<FeedChangeEvent>()
        val first = FakeService(firstStream.receiveAsFlow()).apply { revision = 100 }
        val second = FakeService(secondStream.receiveAsFlow()).apply {
            items.remove("b.md")
            savedPreferences = AppPreferences(theme = ReaderTheme.LIGHT)
        }
        var attempts = 0
        val model = FeedReaderViewModel(backgroundScope) { use ->
            when (++attempts) {
                1 -> use(first)
                2, 3 -> error("WebSocket unavailable")
                else -> use(second)
            }
        }
        runCurrent()
        val detail = assertNotNull(model.ui.selectedDetail)
        model.onReaderHeadings("a.md", listOf(heading))
        firstStream.close()
        runCurrent()
        assertIs<FeedConnectionState.Disconnected>(model.ui.connectionState)
        assertSame(detail, model.ui.selectedDetail)
        advanceTimeBy(499)
        assertEquals(1, attempts)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, attempts)
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(3, attempts)
        advanceTimeBy(1999)
        assertEquals(3, attempts)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(4, attempts)
        assertEquals(FeedConnectionState.Connected, model.ui.connectionState)
        assertEquals(listOf("a.md", "c.md"), model.ui.ids)
        assertEquals(second.savedPreferences, model.ui.preferences)
        assertSame(detail, model.ui.selectedDetail)
        assertEquals(listOf(heading), model.ui.headings)
        second.items.remove("a.md")
        secondStream.send(FeedChangeEvent.ArticleRemoved("a.md"))
        runCurrent()
        assertEquals("c.md", model.ui.selectedDetail?.summary?.id)
        model.close()
        advanceTimeBy(30_000)
        assertEquals(4, attempts)
    }

    private fun TestScope.start(backend: FakeService = FakeService()): FeedReaderViewModel =
        FeedReaderViewModel(backend, backgroundScope).also { runCurrent() }

    private fun assertContainsError(model: FeedReaderViewModel, reason: String) {
        assertTrue(assertNotNull(model.ui.errorMessage).contains(reason))
    }

    private val FeedReaderViewModel.ui get() = state.value
    private val FeedReaderUiState.ids get() = visibleItems.map { it.id }
}

private val heading = TocHeading("intro", 1, "开头")

private class FakeService(customStream: Flow<FeedChangeEvent>? = null) : FeedReaderService {
    private val events = MutableSharedFlow<FeedChangeEvent>(extraBufferCapacity = 16)
    private val stream = customStream ?: events
    val items = listOf(
        article("c.md", "2026-11-27", "数学", "数学", emptyList()),
        article("a.md", "2026-11-29", "Kotlin 协程", "工程", listOf("kotlin")),
        article("d.md", "2026-11-26", "归档", "工程", emptyList(), status = FeedStatus.ARCHIVED),
        article("b.md", "2026-11-28", "Wasm", "工程", listOf("kotlin"), body = "# Wasm\n\nOnly in body"),
    ).associateByTo(mutableMapOf()) { it.summary.id }
    var revision = 1L
    var savedPreferences = AppPreferences(ReaderTheme.DARK, 19)
    var archiveReply: CompletableDeferred<Unit>? = null
    var beforeArticle: suspend (String) -> Unit = {}
    var beforePreferenceSave: suspend () -> Unit = {}
    var externalFailure: String? = null
    var refreshes = 0
    val articleReads = mutableListOf<String>()
    val archiveCalls = mutableListOf<Pair<String, Boolean>>()
    val progressWrites = mutableListOf<Pair<String, Double>>()
    val preferenceWrites = mutableListOf<AppPreferences>()
    val openedUrls = mutableListOf<String>()
    val searches = mutableListOf<FeedQuery>()

    fun snapshot(): FeedSnapshot {
        val summaries = items.values.map { it.summary }
        val unreadCount = summaries.count { it.status == FeedStatus.UNREAD }
        val facets = FeedFacetCounts(unreadCount, summaries.size - unreadCount, emptyList(), emptyList(), emptyList())
        return FeedSnapshot("resources", summaries, facets, revision)
    }

    fun putSummary(summary: FeedItemSummary) {
        items[summary.id] = items.getValue(summary.id).copy(summary = summary)
        revision++
    }

    fun emit(event: FeedChangeEvent) { check(events.tryEmit(event)) }

    override suspend fun getFeedSnapshot() = snapshot()
    override suspend fun searchFeeds(query: FeedQuery): List<FeedItemSummary> {
        searches += query
        return items.values.filter { it.markdownBody.contains(query.searchKeyword, ignoreCase = true) }.map { it.summary }
    }

    override suspend fun getArticle(id: String): FeedItemDetail {
        articleReads += id
        beforeArticle(id)
        return items.getValue(id)
    }

    override suspend fun setArchived(id: String, archived: Boolean): FeedItemSummary {
        archiveCalls += id to archived
        val moved = items.getValue(id).summary.copy(status = if (archived) FeedStatus.ARCHIVED else FeedStatus.UNREAD)
        putSummary(moved)
        if (archiveReply != null) {
            emit(FeedChangeEvent.SnapshotUpdated(snapshot()))
            archiveReply?.await()
        }
        return moved
    }

    override suspend fun updateReadingProgress(id: String, scrollRatio: Double) {
        progressWrites += id to scrollRatio
    }

    override suspend fun getPreferences() = savedPreferences
    override suspend fun savePreferences(preferences: AppPreferences): AppPreferences {
        preferenceWrites += preferences
        beforePreferenceSave()
        savedPreferences = preferences
        return preferences
    }

    override suspend fun openExternalUrl(url: String) {
        externalFailure?.let { error(it) }
        openedUrls += url
    }

    override suspend fun refreshIndex(): FeedSnapshot {
        refreshes++
        revision++
        return snapshot()
    }

    override fun observeChanges() = stream
}

private fun article(
    id: String,
    date: String,
    title: String,
    category: String,
    tags: List<String>,
    status: FeedStatus = FeedStatus.UNREAD,
    body: String = "# $title",
) = FeedItemDetail(
    summary = FeedItemSummary(id, status, title, "Lin", date, category, tags, "https://example.com/$id", "", 0, 1, false, false, 0.0),
    markdownBody = body,
    fileModifiedEpochMs = 1,
)
