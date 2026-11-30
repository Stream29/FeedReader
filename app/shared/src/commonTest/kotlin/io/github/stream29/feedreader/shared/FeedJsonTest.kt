package io.github.stream29.feedreader.shared

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class FeedJsonTest {
    private val json = FeedJson.instance
    private val item = FeedItemSummary(
        id = "2026-11-29-技术笔记.md",
        status = FeedStatus.UNREAD,
        title = "技术笔记",
        author = "作者",
        date = "2026-11-29",
        category = "编程",
        tags = listOf("Kotlin", "Wasm"),
        sourceUrl = "https://example.com/notes",
        excerpt = "摘要",
        wordCount = 1200,
        estimatedMinutes = 6,
        hasMermaid = true,
        hasMath = false,
        readingProgress = 0.375,
    )
    private val archivedItem = item.copy(id = "archived-note.md", status = FeedStatus.ARCHIVED, sourceUrl = null)
    private val category = FeedFacetCount("编程", 2)
    private val facets = FeedFacetCounts(
        unreadCount = 1,
        archivedCount = 1,
        categories = listOf(category),
        tags = listOf(FeedFacetCount("Kotlin", 2), FeedFacetCount("Wasm", 2)),
        authors = listOf(FeedFacetCount("作者", 2)),
    )
    private val snapshot = FeedSnapshot("resources", listOf(item, archivedItem), facets, Long.MAX_VALUE)

    @Test
    fun itemFacetAndSnapshotRoundTrips() {
        assertRoundTrip(item)
        assertRoundTrip(archivedItem)
        assertRoundTrip(FeedItemDetail(item, "# 正文\n\n`val answer = 42`", 1_795_910_400_000L))
        assertRoundTrip(category)
        assertRoundTrip(facets)
        assertRoundTrip(snapshot)
    }

    @Test
    fun queryAndPreferencesRoundTrips() {
        assertRoundTrip(FeedQuery())
        assertRoundTrip(FeedQuery(null, "编程", "Wasm", "作者", "查找", FeedSortOrder.TITLE_ASC))
        assertRoundTrip(AppPreferences())
        assertRoundTrip(AppPreferences(ReaderTheme.DARK, 24, LeftToolWindow.FILTERS, RightToolWindow.DETAILS, 410, 280))
        assertRoundTrip(AppPreferences(leftToolWindow = null, rightToolWindow = null))
    }

    @Test
    fun enumRoundTrips() {
        FeedStatus.entries.forEach { assertRoundTrip(it) }
        FeedSortOrder.entries.forEach { assertRoundTrip(it) }
        ReaderTheme.entries.forEach { assertRoundTrip(it) }
        LeftToolWindow.entries.forEach { assertRoundTrip(it) }
        RightToolWindow.entries.forEach { assertRoundTrip(it) }
    }

    @Test
    fun defaultsAndExplicitNullHaveDistinctWireRepresentations() {
        assertEquals(FeedQuery(), json.decodeFromString<FeedQuery>("{}"))
        assertEquals(AppPreferences(), json.decodeFromString<AppPreferences>("{}"))
        val defaults = json.parseToJsonElement(json.encodeToString(FeedQuery())).jsonObject
        assertEquals("UNREAD", defaults.getValue("status").jsonPrimitive.content)
        assertEquals(FeedQuery(status = null), json.decodeFromString<FeedQuery>("""{"status":null}"""))
        val allItems = json.parseToJsonElement(json.encodeToString(FeedQuery(status = null))).jsonObject
        assertEquals(JsonNull, allItems.getValue("status"))
        assertEquals(FeedQuery(), json.decodeFromString<FeedQuery>("""{"futureField":true}"""))
    }

    @Test
    fun legacyPreferencesKeepThemeAndFontAndUseNewPaneDefaults() {
        val preferences = json.decodeFromString<AppPreferences>(
            """{"theme":"DARK","fontSizePx":20,"sidebarCollapsed":true,"tocVisible":false}""",
        )
        assertEquals(AppPreferences(ReaderTheme.DARK, 20, LeftToolWindow.ARTICLES, RightToolWindow.STRUCTURE, 320, 240), preferences)
    }

    @Test
    fun allEventsRoundTripThroughTheSealedSerializerWithStableDiscriminators() {
        val events = mapOf<String, FeedChangeEvent>(
            "snapshotUpdated" to FeedChangeEvent.SnapshotUpdated(snapshot),
            "articleUpdated" to FeedChangeEvent.ArticleUpdated(archivedItem),
            "articleRemoved" to FeedChangeEvent.ArticleRemoved(item.id),
        )
        val serializer = FeedChangeEvent.serializer()
        for ((type, event) in events) {
            val text = json.encodeToString(serializer, event)
            assertEquals(type, json.parseToJsonElement(text).jsonObject.getValue("type").jsonPrimitive.content)
            assertEquals(event, json.decodeFromString(serializer, text))
        }
    }

    private inline fun <reified T> assertRoundTrip(value: T) {
        assertEquals(value, json.decodeFromString<T>(json.encodeToString(value)))
    }
}
