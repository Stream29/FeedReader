@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.feedreader.desktop.storage

import io.github.stream29.feedreader.shared.FeedStatus
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.getenv
import platform.posix.lstat
import platform.posix.stat
import kotlin.test.*

class RealMyFeedCorpusTest {
    @Test
    fun readsAndValidatesEveryArticleWithoutWriting() = runBlocking {
        val fixture = getenv("FEEDREADER_TEST_CORPUS")?.toKString()
        val root = Path(fixture ?: "/home/stream/ACodeSpace/push/MyFeed/resources")
        if (!SystemFileSystem.exists(root)) {
            assertNull(fixture, "Configured corpus fixture not found: $root")
            println("MyFeed corpus not found at $root; read-only acceptance not run.")
            return@runBlocking
        }

        val archived = Path(root, "archived")
        val unreadBefore = listDirectMarkdown(root)
        val archivedBefore = listDirectMarkdown(archived)
        val repository = LocalFeedRepository(root, readOnly = true)
        val snapshot = repository.getFeedSnapshot()
        val items = snapshot.items
        assertTrue(items.size >= 370, "Expected at least 370 corpus articles; found ${items.size}")
        assertEquals(unreadBefore.size, snapshot.facets.unreadCount)
        assertEquals(archivedBefore.size, snapshot.facets.archivedCount)
        assertEquals(unreadBefore.keys, items.filter { it.status == FeedStatus.UNREAD }.map { it.id }.toSet())
        assertEquals(archivedBefore.keys, items.filter { it.status == FeedStatus.ARCHIVED }.map { it.id }.toSet())
        for (item in items) {
            assertTrue(item.title.isNotBlank(), "No title: ${item.id}")
            assertNotNull(runCatching { LocalDate.parse(item.date) }.getOrNull(), "Invalid date '${item.date}': ${item.id}")
            assertTrue(item.estimatedMinutes >= 1, "Invalid reading time: ${item.id}")
        }
        val mermaid = items.count { it.hasMermaid }
        val math = items.count { it.hasMath }
        assertTrue(mermaid > 0, "No Mermaid articles detected")
        assertTrue(math > 0, "No math articles detected")
        val samples = listOf(items.first { it.hasMath }, items.first { it.hasMermaid }).distinct()
        for (item in samples) {
            val detail = repository.getArticle(item.id)
            assertEquals(item, detail.summary)
            assertTrue(detail.markdownBody.isNotBlank(), "No body: ${item.id}")
        }
        assertEquals(unreadBefore, listDirectMarkdown(root))
        assertEquals(archivedBefore, listDirectMarkdown(archived))
        println("MyFeed corpus (read-only): ${items.size} articles, ${unreadBefore.size} unread, " +
            "${archivedBefore.size} archived, $mermaid Mermaid, $math math; all titles and dates valid.")
    }

    private data class CorpusStamp(val bytes: Long, val modifiedSeconds: Long, val modifiedNanos: Long)

    private fun listDirectMarkdown(directory: Path): Map<String, CorpusStamp> {
        if (!SystemFileSystem.exists(directory)) return emptyMap()
        return buildMap {
            for (entry in SystemFileSystem.list(directory)) {
                if (!entry.name.endsWith(".md") || entry.name.startsWith('.')) continue
                memScoped {
                    val info = alloc<stat>()
                    assertEquals(0, lstat(entry.toString(), info.ptr), "Cannot stat $entry")
                    if (info.st_mode.toInt() and S_IFMT == S_IFREG) {
                        put(entry.name, CorpusStamp(info.st_size, info.st_mtim.tv_sec, info.st_mtim.tv_nsec))
                    }
                }
            }
        }
    }
}
