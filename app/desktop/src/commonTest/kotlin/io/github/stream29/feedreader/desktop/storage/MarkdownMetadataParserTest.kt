package io.github.stream29.feedreader.desktop.storage

import io.github.stream29.feedreader.shared.FeedStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MarkdownMetadataParserTest {
    @Test
    fun frontMatterWinsAndPreservesBodyAndFileAttributes() {
        val body = "# 正文标题\r\n\r\n中文 **two words** and [link](https://example.org).\r\n"
        val front = listOf(
            "\uFEFF---", """title: "标题: \"引号\" # 保留" # 注释""",
            "author: 'O''Connor'", "date: 2025-07-01", "category: 工程",
            "tags:", "- Kotlin", "  - '编译, 原理'", "  - Kotlin # 去重", "bvid: BV1example", "---",
        ).joinToString("\r\n", postfix = "\r\n")
        val detail = MarkdownMetadataParser.parse("2024-01-10-other.md", front + body, FeedStatus.ARCHIVED, 42)
        val item = detail.summary
        assertEquals(body, detail.markdownBody)
        assertEquals(42L, detail.fileModifiedEpochMs)
        assertEquals(FeedStatus.ARCHIVED, item.status)
        assertEquals("标题: \"引号\" # 保留", item.title)
        assertEquals("O'Connor", item.author)
        assertEquals("2025-07-01", item.date)
        assertEquals("工程", item.category)
        assertEquals(listOf("Kotlin", "编译, 原理"), item.tags)
        assertEquals("https://www.bilibili.com/video/BV1example", item.sourceUrl)
        assertEquals("中文 two words and link.", item.excerpt)
        assertEquals(6, item.wordCount)
        assertEquals(1, item.estimatedMinutes)
    }

    @Test
    fun inlineTagsRespectQuotesCommasAndComments() {
        val item = parse("""tags: [native, "a, b", 'C#', 'it''s fine', native,] # trailing comment""")
        assertEquals(listOf("native", "a, b", "C#", "it's fine"), item.tags)
        assertEquals(emptyList(), parse("tags: []").tags)
    }

    @Test
    fun supportedSourceFieldsAndExplicitUrlPrecedence() {
        assertEquals("https://www.youtube.com/watch?v=aa_B-12", parse("youtube_id: 'aa_B-12'").sourceUrl)
        assertEquals("https://www.youtube.com/watch?v=xyz", parse("youtubeId: xyz").sourceUrl)
        assertEquals("https://www.bilibili.com/video/BV123", parse("bvid: BV123").sourceUrl)
        assertEquals(
            "https://example.org/video#section",
            parse("youtubeId: ignored\nsource_url: https://example.org/video#section").sourceUrl,
        )
        assertEquals("https://www.youtube.com/watch?v=xyz", parse("source_url: javascript:void(0)\nyoutubeId: xyz").sourceUrl)
    }

    @Test
    fun legacyHeaderExtractsFirstLinkAndPrefersFilenameDate() {
        val markdown = """
            # **旧文章**

            > - **UP 主**：**讲者甲**
            > - **发布日期：** 2022-01-14
            > - **视频**: [链接](https://example.org/watch?q=1)
            > - **参考**: https://example.org/other

            ---

            **这是**正文，含 [参考链接](https://example.org/post)。
        """.trimIndent()
        val detail = MarkdownMetadataParser.parse("2023-04-05-legacy.md", markdown)
        assertEquals(markdown, detail.markdownBody)
        assertEquals("旧文章", detail.summary.title)
        assertEquals("2023-04-05", detail.summary.date)
        assertEquals("讲者甲", detail.summary.author)
        assertEquals("https://example.org/watch?q=1", detail.summary.sourceUrl)
        assertEquals("未分类", detail.summary.category)
        assertEquals(emptyList(), detail.summary.tags)
        assertEquals("这是正文，含 参考链接。", detail.summary.excerpt)
    }

    @Test
    fun legacyUsesValidQuotedDateAndFilenameWhenNoH1() {
        for (key in listOf("主讲", "主讲人", "原创作者", "来源公众号", "现场主讲人")) {
            val item = MarkdownMetadataParser.parse(
                "2023-02-30-fallback.md",
                "> **$key**: Alice\n> **发布日期**: 发布于 2024-02-29\n\n## 不是 H1",
            ).summary
            assertEquals("fallback", item.title)
            assertEquals("2024-02-29", item.date)
            assertEquals("Alice", item.author)
        }
        assertEquals(
            "2024-09-02",
            MarkdownMetadataParser.parse("date.md", "> **发布日期：** 2024年9月2日").summary.date,
        )
        assertEquals("", MarkdownMetadataParser.parse("undated.md", "# Valid title").summary.date)
        assertEquals("1970-01-01", MarkdownMetadataParser.parse("README.md", "# Intro", fileModifiedEpochMs = 0).summary.date)
    }

    @Test
    fun doesNotMistakeRuleForFrontMatterOrCodeForATitle() {
        val body = "---\n\n```\n# Code\n```\n\n# Actual ###\n\nBody\n\n---\n"
        val item = MarkdownMetadataParser.parse("2026-11-29-fallback.md", body)
        assertEquals(body, item.markdownBody)
        assertEquals("Actual", item.summary.title)
    }

    @Test
    fun detectsMermaidAndMathOutsideCode() {
        val body = "```mermaid\nflowchart TD\n```\n\n$$\na^2+b^2=c^2\n$$"
        val item = MarkdownMetadataParser.parse("diagram.md", body).summary
        assertTrue(item.hasMermaid)
        assertTrue(item.hasMath)
        assertTrue(MarkdownMetadataParser.parse("math.md", "得到 ${'$'}x+1${'$'}。").summary.hasMath)
        assertTrue(MarkdownMetadataParser.parse("quote.md", "> ~~~mermaid\n> graph TD\n> ~~~").summary.hasMermaid)
    }

    @Test
    fun ignoresNestedFenceTextInlineCodeIndentedCodeAndEscapedDollars() {
        val body = "````sh\n```mermaid\n\$\$\n```\n\$x\$\n````\n\n" +
            "    \$y\$\n\n`\$\$` and \\\$x\\\$ with a price of \$12 and \$14.\n\n" +
            "This is `multiline\n\$code\$`.\n\n1. ```sh\n   echo \$x\$\n   ```"
        val item = MarkdownMetadataParser.parse("code.md", body).summary
        assertFalse(item.hasMermaid)
        assertFalse(item.hasMath)
    }

    @Test
    fun excerptIsBoundedAndReadingTimeRoundsUp() {
        val result = MarkdownMetadataParser.parse("untitled.md", "汉".repeat(400) + " 𠀀 Word")
        val item = result.summary
        assertEquals(402, item.wordCount)
        assertEquals(2, item.estimatedMinutes)
        assertEquals(161, item.excerpt.length)
        assertTrue(item.excerpt.endsWith('…'))
        assertNotNull(item.title.takeIf(String::isNotBlank))
    }

    private fun parse(fields: String) =
        MarkdownMetadataParser.parse("2026-11-29-fallback.md", "---\n$fields\n---\n\n# 内容").summary
}
