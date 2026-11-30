package io.github.stream29.feedreader.desktop.host

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ExternalUrlLauncherTest {
    @Test
    fun rejectsNonHttpAndCommandCharactersBeforeInvokingHandler() = runBlocking {
        val launcher = ExternalUrlLauncher { error("Rejected URL reached the launcher") }
        for (url in listOf(
            "file:///tmp/article",
            "javascript:alert(1)",
            "https://example.test/\nnext",
            "https://example.test/\rnext",
            "https://example.test/\u0000next",
            "https://example.test/`example`",
            "https://example.test/\$(example)",
            "https://example.test/;example",
            "https://example.test/&&example",
            "https://example.test/a|b",
        )) {
            assertFailsWith<IllegalArgumentException> { launcher.open(url) }
        }
    }

    @Test
    fun forwardsHttpAndHttpsWithoutRewritingArguments() = runBlocking {
        val urls = listOf("http://example.test/article", "https://example.test/watch?v=abc&t=12#notes")
        val launched = mutableListOf<String>()
        val launcher = ExternalUrlLauncher { launched.add(it) }
        urls.forEach { launcher.open(it) }
        assertEquals(urls, launched)
    }
}
