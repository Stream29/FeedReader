package io.github.stream29.feedreader.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FeedInputValidationTest {
    @Test
    fun acceptsArticleFilenamesUnchanged() {
        val ids = listOf("feed.md", "2026-11-29-技术 笔记.v2.md", "a".repeat(252) + ".md")
        for (id in ids) assertEquals(id, FeedInputValidation.requireValidArticleId(id))
    }

    @Test
    fun rejectsInvalidArticleIds() {
        val ids = listOf(
            "", " ", "no-suffix", "foo.MD", "foo.md.bak", "a".repeat(253) + ".md",
            "../etc/passwd.md", "/tmp/foo.md", "archived/foo.md", "archived\\foo.md", "foo..bar.md",
            "C:foo.md", "foo:bar.md", "foo\u0000.md", "foo\nbar.md", "foo\u007fbar.md", "foo\u0085bar.md",
            " foo.md", "\u00a0foo.md", "foo.md ",
        )
        for (id in ids) {
            assertFailsWith<IllegalArgumentException>("Invalid ID: ${id.encodeToByteArray().contentToString()}") {
                FeedInputValidation.requireValidArticleId(id)
            }
        }
    }

    @Test
    fun acceptsAbsoluteHttpLinksUnchanged() {
        val urls = listOf(
            "http://example.com",
            "hTtPs://EXAMPLE.com:8443/技术?keyword=kotlin%20wasm#intro",
            "https://example.com#intro",
            "https://example.com?query=a/b",
            "https://xn--bcher-kva.example./",
            "http://localhost:65535/",
            "http://127.0.0.1:8080/",
            "http://[::1]:8080/",
            "https://[2001:db8:0:0:0:0:0:1]/",
            "http://[::ffff:192.0.2.1]/",
        )
        for (url in urls) assertEquals(url, FeedInputValidation.requireValidExternalUrl(url))
    }

    @Test
    fun rejectsUnsafeOrMalformedExternalLinks() {
        val urls = listOf(
            "", " ", "/relative", "//example.com", "file:///etc/passwd", "javascript:alert(1)",
            "data:text/plain,hello", "https:/example.com", "httpſ://example.com",
            "https://", "https:///foo", "https://?q=foo", "https://#foo", "https://:443/foo",
            "https://example.com\nfoo", "https://example.com/\r\nfoo", "https://example.com/\u0000foo",
            "https://example.com/\u007ffoo", "https://example.com/\u0085foo", "https://example.com/\u00a0foo",
            "https://example.com/foo bar", " https://example.com", "https://example.com\t",
            "https://example.com\\foo", "https://user@example.com", "https://%65xample.com",
            "https://example..com", "https://-example.com", "https://example.com:",
            "https://example.com:65536", "https://example.com:-1", "https://example.com:noport",
            "https://[::1", "https://[]", "https://[gggg::1]", "https://[1::2::3]",
            "https://[::ffff:192.0.2.256]", "https://example.com/%", "https://example.com/%g0",
        )
        for (url in urls) {
            assertFailsWith<IllegalArgumentException>("Invalid external URL: $url") {
                FeedInputValidation.requireValidExternalUrl(url)
            }
        }
    }

    @Test
    fun clampsFiniteScrollRatiosAndRejectsNonFiniteValues() {
        val cases = listOf(-Double.MAX_VALUE to 0.0, 0.0 to 0.0, 0.375 to 0.375, 1.0 to 1.0, Double.MAX_VALUE to 1.0)
        for ((input, expected) in cases) {
            assertEquals(expected, FeedInputValidation.normalizeScrollRatio(input))
        }
        for (input in listOf(Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY)) {
            assertFailsWith<IllegalArgumentException> { FeedInputValidation.normalizeScrollRatio(input) }
        }
    }

    @Test
    fun clampsFontSizesToTheSupportedRange() {
        val cases = listOf(Int.MIN_VALUE to 12, 12 to 12, 16 to 16, 28 to 28, Int.MAX_VALUE to 28)
        for ((input, expected) in cases) {
            assertEquals(expected, FeedInputValidation.normalizeFontSizePx(input))
        }
    }

    @Test
    fun clampsEachPaneWidthToItsOwnRange() {
        val leftCases = listOf(Int.MIN_VALUE to 220, 220 to 220, 320 to 320, 520 to 520, Int.MAX_VALUE to 520)
        val rightCases = listOf(Int.MIN_VALUE to 180, 180 to 180, 240 to 240, 420 to 420, Int.MAX_VALUE to 420)
        for ((input, expected) in leftCases) {
            assertEquals(expected, FeedInputValidation.normalizeLeftPaneWidthDp(input))
        }
        for ((input, expected) in rightCases) {
            assertEquals(expected, FeedInputValidation.normalizeRightPaneWidthDp(input))
        }
    }
}
