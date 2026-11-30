@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.feedreader.desktop.storage

import io.github.stream29.feedreader.shared.AppPreferences
import io.github.stream29.feedreader.shared.FeedChangeEvent
import io.github.stream29.feedreader.shared.FeedFacetCount
import io.github.stream29.feedreader.shared.FeedQuery
import io.github.stream29.feedreader.shared.FeedSortOrder
import io.github.stream29.feedreader.shared.FeedStatus
import io.github.stream29.feedreader.shared.LeftToolWindow
import io.github.stream29.feedreader.shared.ReaderTheme
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import platform.posix.S_IFDIR
import platform.posix.S_IFMT
import platform.posix.lstat
import platform.posix.mkfifo
import platform.posix.mkdtemp
import platform.posix.rmdir
import platform.posix.stat
import platform.posix.symlink
import platform.posix.unlink
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class LocalFeedRepositoryTest {
    @Test
    fun snapshotSearchFacetsAndArticleBody() = withFixture { fixture ->
        val archived = fixture.archived()
        write(Path(fixture.feed, alpha), article("Alpha", "Ada", "Systems", "[Kotlin, Native]", "正文 SearchNeedle"))
        write(Path(fixture.feed, bravo), article("Bravo", "Bob", "Systems", "[Kotlin]", "Another article"))
        write(Path(archived, charlie), article("Charlie", "Ada", "Theory", "[Math]", "Archived body"))
        write(Path(fixture.feed, ".hidden.md"), "# Hidden")
        write(Path(fixture.feed, "notes.txt"), "Not Markdown")
        fs.createDirectories(Path(fixture.feed, "subdir"))
        write(Path(fixture.feed, "subdir", "ignored.md"), "# Nested")
        assertEquals(0, mkfifo(Path(fixture.feed, "pipe.md").toString(), 0x180u))

        val repository = fixture.repository()
        val snapshot = repository.getFeedSnapshot()
        assertEquals("feed", snapshot.feedDirName)
        assertEquals(listOf(alpha, bravo, charlie), snapshot.items.map { it.id })
        assertEquals(2, snapshot.facets.unreadCount)
        assertEquals(1, snapshot.facets.archivedCount)
        assertEquals(listOf(FeedFacetCount("Systems", 2), FeedFacetCount("Theory", 1)), snapshot.facets.categories)
        assertEquals(listOf(FeedFacetCount("Ada", 2), FeedFacetCount("Bob", 1)), snapshot.facets.authors)
        assertEquals(listOf(FeedFacetCount("Kotlin", 2), FeedFacetCount("Math", 1), FeedFacetCount("Native", 1)), snapshot.facets.tags)
        assertEquals(listOf(bravo, alpha), repository.searchFeeds(FeedQuery(sortOrder = FeedSortOrder.DATE_ASC)).map { it.id })
        assertEquals(listOf(alpha, bravo, charlie), repository.searchFeeds(
            FeedQuery(status = null, sortOrder = FeedSortOrder.TITLE_ASC),
        ).map { it.id })
        for (keyword in listOf("SeaRCHneedle", "ada", "SYSTEMS", "Native", "正文", "ALPHA")) {
            assertEquals(alpha, repository.searchFeeds(FeedQuery(searchKeyword = keyword)).first().id)
        }
        val query = FeedQuery(null, category = "theory", tag = "math", author = "ada", searchKeyword = "archived")
        assertEquals(charlie, repository.searchFeeds(query).single().id)
        val scoped = repository.getFeedSnapshot(query)
        assertEquals(listOf(FeedFacetCount("Theory", 1)), scoped.facets.categories)
        assertEquals(2, scoped.facets.unreadCount)
        assertEquals(1, scoped.facets.archivedCount)
        val detail = repository.getArticle(alpha)
        assertEquals("正文 SearchNeedle", detail.markdownBody.trim())
        assertTrue(detail.fileModifiedEpochMs > 0)
    }

    @Test
    fun archiveAndUnarchiveAreImmediateIdempotentAndPreserveBytesAndProgress() = withFixture { fixture ->
        val content = "# Alpha\n\n正文\r\n"
        val unread = Path(fixture.feed, alpha)
        val archived = Path(fixture.feed, "archived", alpha)
        write(unread, content)
        val repository = fixture.repository()
        val initial = repository.getFeedSnapshot()
        repository.updateReadingProgress(alpha, 0.6)
        val before = repository.getFeedSnapshot()
        assertTrue(before.revision > initial.revision)

        val event = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(5.seconds) { repository.observeChanges().filterIsInstance<FeedChangeEvent.SnapshotUpdated>().first() }
        }
        assertEquals(FeedStatus.ARCHIVED, repository.setArchived(alpha, true).status)
        val changed = event.await().snapshot
        assertEquals(before.revision + 1, changed.revision)
        assertEquals(0, changed.facets.unreadCount)
        assertEquals(1, changed.facets.archivedCount)
        assertFalse(fs.exists(unread))
        assertEquals(content, read(archived))
        assertEquals(0.6, repository.getArticle(alpha).summary.readingProgress)
        assertEquals(FeedStatus.ARCHIVED, repository.setArchived(alpha, true).status)
        assertEquals(changed.revision, repository.getFeedSnapshot().revision)

        assertEquals(FeedStatus.UNREAD, repository.setArchived(alpha, false).status)
        assertEquals(changed.revision + 1, repository.getFeedSnapshot().revision)
        assertFalse(fs.exists(archived))
        assertEquals(content, read(unread))
        assertEquals(0.6, fixture.repository().getArticle(alpha).summary.readingProgress)
        assertEquals(FeedStatus.UNREAD, repository.setArchived(alpha, false).status)
    }

    @Test
    fun conflictingTargetsAreNeverOverwrittenInEitherDirection() = withFixture { fixture ->
        val unread = Path(fixture.feed, alpha)
        val archived = Path(fixture.archived(), alpha)
        write(unread, "# First\n")
        write(archived, "# Second\n")
        val repository = fixture.repository()
        val before = repository.getFeedSnapshot()
        for ((archive, status) in listOf(true to FeedStatus.ARCHIVED, false to FeedStatus.UNREAD)) {
            val failure = assertFailsWith<ArchiveConflictException> { repository.setArchived(alpha, archive) }
            assertEquals(status, failure.targetStatus)
            assertEquals(alpha, failure.articleId)
        }
        assertEquals(before, repository.getFeedSnapshot())
        assertEquals("# First\n", read(unread))
        assertEquals("# Second\n", read(archived))
    }

    @Test
    fun symlinkAtDestinationConflictsEvenWhenDangling() = withFixture { fixture ->
        val source = Path(fixture.feed, alpha)
        val dest = Path(fixture.archived(), alpha)
        val missing = Path(fixture.root, "nonexistent.md")
        write(source, "# Original")
        assertEquals(0, symlink(missing.toString(), dest.toString()))
        assertFailsWith<ArchiveConflictException> { fixture.repository().setArchived(alpha, true) }
        assertEquals("# Original", read(source))
        assertFalse(fs.exists(missing))
        // Unlinking the still-dangling entry must leave the original filesystem names untouched.
        assertEquals(0, unlink(dest.toString()))
    }

    @Test
    fun rejectsTraversalAndArticleLinksIncludingAfterIndexing() = withFixture { fixture ->
        val outside = Path(fixture.root, "outside.md")
        val unread = Path(fixture.feed, alpha)
        val link = Path(fixture.archived(), bravo)
        write(outside, "# Outside")
        write(unread, "# In scope")
        assertEquals(0, symlink(outside.toString(), link.toString()))
        val repository = fixture.repository()
        assertEquals(listOf(alpha), repository.getFeedSnapshot().items.map { it.id })

        for (id in listOf("../outside.md", "archived/$alpha", "archived\\$alpha", "/tmp/outside.md", "a..md", ".hidden.md")) {
            assertFailsWith<IllegalArgumentException> { repository.getArticle(id) }
            assertFailsWith<IllegalArgumentException> { repository.setArchived(id, true) }
        }
        fs.delete(unread)
        assertEquals(0, symlink(outside.toString(), unread.toString()))
        for (id in listOf(alpha, bravo)) {
            assertFailsWith<NoSuchElementException> { repository.getArticle(id) }
            assertFailsWith<NoSuchElementException> { repository.setArchived(id, true) }
            assertFailsWith<NoSuchElementException> { repository.setArchived(id, false) }
        }
        assertTrue(repository.refreshIndex().items.isEmpty())
        assertEquals("# Outside", read(outside))
    }

    @Test
    fun doesNotFollowAnArchivedDirectorySymlink() = withFixture { fixture ->
        val outside = Path(fixture.root, "outside")
        fs.createDirectories(outside)
        write(Path(outside, bravo), "# Outside")
        val archive = Path(fixture.feed, "archived")
        assertEquals(0, symlink(outside.toString(), archive.toString()))
        write(Path(fixture.feed, alpha), "# In scope")
        val repository = fixture.repository()
        assertEquals(listOf(alpha), repository.getFeedSnapshot().items.map { it.id })
        assertFailsWith<NoSuchElementException> { repository.getArticle(bravo) }
        assertFailsWith<IOException> { repository.setArchived(alpha, true) }
        assertFalse(fs.exists(Path(outside, alpha)))
        assertEquals("# In scope", read(Path(fixture.feed, alpha)))
        fs.delete(archive)
    }

    @Test
    fun readOnlyRepositoryRejectsAllMutations() = withFixture { fixture ->
        val path = Path(fixture.feed, alpha)
        write(path, "# Original")
        val repository = LocalFeedRepository(fixture.feed, ReadingStateStore(fixture.state), readOnly = true)
        assertEquals(alpha, repository.getFeedSnapshot().items.single().id)
        assertFailsWith<IllegalStateException> { repository.setArchived(alpha, true) }
        assertFailsWith<IllegalStateException> { repository.updateReadingProgress(alpha, 0.5) }
        assertFailsWith<IllegalStateException> { repository.savePreferences(AppPreferences(theme = ReaderTheme.DARK)) }
        assertFalse(fs.exists(Path(fixture.feed, "archived")))
        assertFalse(fs.exists(fixture.state))
        assertEquals("# Original", read(path))
    }

    @Test
    fun readingStateAtomicallyReplacesJsonAndCanBeReopened() = withFixture { fixture ->
        val store = ReadingStateStore(fixture.state)
        assertEquals(AppPreferences(), store.getPreferences())
        assertFalse(fs.exists(fixture.state))
        store.updateReadingProgress(alpha, 0.25)
        fs.source(fixture.state).buffered().use { previousFile ->
            store.updateReadingProgress(alpha, 1.5)
            store.updateReadingProgress(bravo, -0.1)
            val preferences = AppPreferences(
                theme = ReaderTheme.DARK, fontSizePx = 80,
                leftToolWindow = LeftToolWindow.FILTERS, rightToolWindow = null,
                leftPaneWidthDp = 900, rightPaneWidthDp = 10,
            )
            val normalized = store.savePreferences(preferences)
            assertEquals(preferences.copy(fontSizePx = 28, leftPaneWidthDp = 520, rightPaneWidthDp = 180), normalized)
            val written = Json.parseToJsonElement(read(fixture.state)).jsonObject.getValue("preferences").jsonObject
            assertEquals(normalized, Json.decodeFromString<AppPreferences>(written.toString()))
            val reloaded = ReadingStateStore(fixture.state)
            assertEquals(1.0, reloaded.getReadingProgress(alpha))
            assertEquals(0.0, reloaded.getReadingProgress(bravo))
            assertEquals(normalized, reloaded.getPreferences())
            val old = Json.parseToJsonElement(previousFile.readString()).jsonObject
            assertEquals("0.25", old.getValue("readingProgress").jsonObject.getValue(alpha).toString())
        }
        assertFailsWith<IllegalArgumentException> { store.updateReadingProgress(alpha, Double.NaN) }
        assertEquals(listOf(fixture.state), fs.list(fixture.state.parent!!))
    }

    @Test
    fun legacyStateKeepsProgressThemeAndFontAndUsesNewPaneDefaults() = withFixture { fixture ->
        fs.createDirectories(fixture.state.parent!!)
        write(
            fixture.state,
            """{"readingProgress":{"$alpha":0.42},"preferences":{"theme":"LIGHT","fontSizePx":22,"sidebarCollapsed":true,"tocVisible":false}}""",
        )
        val store = ReadingStateStore(fixture.state)
        assertEquals(0.42, store.getReadingProgress(alpha))
        assertEquals(AppPreferences(theme = ReaderTheme.LIGHT, fontSizePx = 22), store.getPreferences())
    }

    @Test
    fun loadingStateClampsAllSizesAndPreservesExplicitlyCollapsedPanes() = withFixture { fixture ->
        fs.createDirectories(fixture.state.parent!!)
        write(
            fixture.state,
            """{"preferences":{"fontSizePx":-3,"leftPaneWidthDp":11,"rightPaneWidthDp":900,"leftToolWindow":null,"rightToolWindow":null}}""",
        )
        assertEquals(
            AppPreferences(fontSizePx = 12, leftToolWindow = null, rightToolWindow = null, leftPaneWidthDp = 220, rightPaneWidthDp = 420),
            ReadingStateStore(fixture.state).getPreferences(),
        )
    }

    @Test
    fun failedStateReplacementDoesNotCommitInMemoryOrLeaveTemporaryFile() = withFixture { fixture ->
        val store = ReadingStateStore(fixture.state)
        assertEquals(0.0, store.getReadingProgress(alpha))
        fs.createDirectories(fixture.state)
        val sentinel = Path(fixture.state, "sentinel")
        write(sentinel, "keep")
        assertFailsWith<IOException> { store.updateReadingProgress(alpha, 0.75) }
        assertEquals(0.0, store.getReadingProgress(alpha))
        assertEquals("keep", read(sentinel))
        assertEquals(listOf(fixture.state), fs.list(fixture.state.parent!!))
    }

    @Test
    fun monitorAnnouncesExternalAdditionModificationAndRemoval() = withFixture { fixture ->
        val repository = fixture.repository()
        val original = repository.getFeedSnapshot()
        val monitor = DirectoryChangeMonitor(this, repository, 20.milliseconds)
        val path = Path(fixture.archived(), bravo)
        try {
            for ((title, change) in listOf<Pair<String?, () -> Unit>>(
                "Added" to { write(path, "# Added") },
                "Modified" to { write(path, "# Modified") },
                null to { fs.delete(path) },
            )) {
                val event = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5.seconds) {
                        repository.observeChanges().filterIsInstance<FeedChangeEvent.SnapshotUpdated>().first {
                            it.snapshot.revision > original.revision && it.snapshot.items.singleOrNull()?.title == title
                        }
                    }
                }
                change()
                val snapshot = event.await().snapshot
                assertEquals(if (title == null) 0 else 1, snapshot.facets.archivedCount)
                assertEquals(title, snapshot.items.singleOrNull()?.title)
            }
        } finally {
            monitor.stop()
        }
    }

    private fun withFixture(block: suspend kotlinx.coroutines.CoroutineScope.(Fixture) -> Unit) = runBlocking {
        val root = memScoped {
            val template = "/tmp/feedreader-storage-test-XXXXXX".cstr.getPointer(this)
            Path(checkNotNull(mkdtemp(template)).toKString())
        }
        try {
            block(Fixture(root))
        } finally {
            deleteTree(root)
        }
    }

    private class Fixture(val root: Path) {
        val feed = Path(root, "feed").also { fs.createDirectories(it) }
        val state = Path(root, "state", "state.json")
        fun archived() = Path(feed, "archived").also { fs.createDirectories(it) }
        fun repository() = LocalFeedRepository(feed, ReadingStateStore(state))
    }

    private companion object {
        val fs = SystemFileSystem
        const val alpha = "2026-02-03-alpha.md"
        const val bravo = "2026-01-02-bravo.md"
        const val charlie = "2025-12-25-charlie.md"

        fun write(path: Path, value: String) = fs.sink(path).buffered().use { it.writeString(value) }
        fun read(path: Path) = fs.source(path).buffered().use { it.readString() }
        fun article(title: String, author: String, category: String, tags: String, body: String) =
            "---\ntitle: $title\nauthor: $author\ncategory: $category\ntags: $tags\n---\n\n$body"

        fun deleteTree(path: Path): Unit = memScoped {
            val entry = alloc<stat>()
            val name = path.toString()
            if (lstat(name, entry.ptr) != 0) return
            if (entry.st_mode.toInt() and S_IFMT == S_IFDIR) {
                fs.list(path).forEach(::deleteTree)
                check(rmdir(name) == 0) { "Cannot remove test directory '$path'" }
            } else {
                check(unlink(name) == 0) { "Cannot remove test entry '$path'" }
            }
        }
    }
}
