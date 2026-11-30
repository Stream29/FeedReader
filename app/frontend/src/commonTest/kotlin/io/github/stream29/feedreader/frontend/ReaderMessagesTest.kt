package io.github.stream29.feedreader.frontend

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReaderMessagesTest {
    private val light = ReaderCommand.SetStyle("light", 17)
    private val dark = ReaderCommand.SetStyle("dark", 20)
    private val a = ReaderCommand.SetArticle("a.md", "# 初稿", 0.4)
    private val b = ReaderCommand.SetArticle("b.md", "# 下一篇", 0.2)

    @Test
    fun usesTheSameKeysAndTypesAsReaderJs() {
        val commands = listOf(
            a to """{"type":"setArticle","id":"a.md","markdown":"# 初稿","initialScrollRatio":0.4}""",
            dark to """{"type":"setStyle","theme":"dark","fontSize":20}""",
            ReaderCommand.SetOccluded(true) to """{"type":"setOccluded","occluded":true}""",
            ReaderCommand.ScrollToHeading("intro") to """{"type":"scrollToHeading","headingId":"intro"}""",
        )
        for ((command, expected) in commands) {
            val encoded = readerMessageJson.encodeToString(ReaderCommand.serializer(), command)
            assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(encoded))
        }
        val events = listOf(
            """{"type":"ready"}""" to ReaderEvent.Ready,
            """{"type":"headings","id":"a.md","headings":[{"id":"intro","level":2,"text":"开头"}]}""" to
                ReaderEvent.Headings("a.md", listOf(TocHeading("intro", 2, "开头"))),
            """{"type":"scrollProgress","id":"a.md","ratio":0.75}""" to ReaderEvent.ScrollProgress("a.md", 0.75),
            """{"type":"openExternalUrl","url":"https://example.test/"}""" to
                ReaderEvent.OpenExternalUrl("https://example.test/"),
        )
        for ((payload, expected) in events) {
            assertEquals(expected, readerMessageJson.decodeFromString(ReaderEvent.serializer(), payload))
        }
    }

    @Test
    fun readyFlushesLatestArticleStyleAndOcclusion() {
        val sent = mutableListOf<ReaderCommand>()
        val sync = ReaderMessageSync { sent += it }
        sync.update(a, light, occluded = false)
        sync.update(b, dark, occluded = true)
        sync.scrollToHeading("old")
        assertTrue(sent.isEmpty())
        assertFalse(sync.acceptsArticleEvent(b.id))

        sync.onReady()
        assertEquals(listOf(dark, b, ReaderCommand.SetOccluded(true)), sent)
        assertFalse(sync.acceptsArticleEvent(a.id))
        assertTrue(sync.acceptsArticleEvent(b.id))
        sync.scrollToHeading("covered")
        assertEquals(3, sent.size)
        sync.update(b, dark, occluded = false)
        sync.scrollToHeading("intro")
        assertEquals(listOf(ReaderCommand.SetOccluded(false), ReaderCommand.ScrollToHeading("intro")), sent.drop(3))
    }

    @Test
    fun progressAndThemeChangesDoNotReloadMarkdownButReturningFromEmptyDoes() {
        val sent = mutableListOf<ReaderCommand>()
        val sync = ReaderMessageSync { sent += it }
        sync.onReady()
        sync.update(a, light, occluded = false)
        sent.clear()

        val updated = a.copy(initialScrollRatio = 0.8)
        sync.update(updated, dark, occluded = false)
        assertEquals(listOf<ReaderCommand>(dark), sent.toList())
        sent.clear()
        sync.update(null, dark, occluded = false)
        assertFalse(sync.acceptsArticleEvent(a.id))
        sync.scrollToHeading("old")
        assertTrue(sent.isEmpty())
        sync.update(updated, dark, occluded = false)
        assertEquals(listOf<ReaderCommand>(updated), sent.toList())
        sent.clear()
        val changed = updated.copy(markdown = "# 改过了")
        sync.update(changed, dark, occluded = false)
        assertEquals(listOf<ReaderCommand>(changed), sent.toList())
    }
}
