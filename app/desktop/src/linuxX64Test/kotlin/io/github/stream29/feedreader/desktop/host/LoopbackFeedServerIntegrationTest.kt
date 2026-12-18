@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.feedreader.desktop.host

import io.github.stream29.feedreader.desktop.storage.LocalFeedRepository
import io.github.stream29.feedreader.desktop.storage.ReadingStateStore
import io.github.stream29.feedreader.shared.AppPreferences
import io.github.stream29.feedreader.shared.FeedChangeEvent
import io.github.stream29.feedreader.shared.FeedJson
import io.github.stream29.feedreader.shared.FeedQuery
import io.github.stream29.feedreader.shared.FeedReaderService
import io.github.stream29.feedreader.shared.FeedSnapshot
import io.github.stream29.feedreader.shared.FeedStatus
import io.github.stream29.feedreader.shared.ReaderTheme
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSocketException
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import kotlinx.rpc.krpc.ktor.client.installKrpc
import kotlinx.rpc.krpc.ktor.client.rpc
import kotlinx.rpc.krpc.serialization.json.json
import kotlinx.rpc.withService
import platform.posix.mkdtemp
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class LoopbackFeedServerIntegrationTest {
    @Test
    fun rejectsUnauthenticatedRequestsAndForgedHandshakeHeaders() = withHost {
        assertEquals(HttpStatusCode.Unauthorized, client.get("$origin/").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("$origin/reader/reader.html").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("$origin/not-a-resource").status)
        assertHandshakeDenied(HttpStatusCode.Unauthorized, origin)

        val rejectedLaunch = client.get(server.launchUrl) { header(HttpHeaders.Host, "localhost:${server.port}") }
        assertEquals(HttpStatusCode.Forbidden, rejectedLaunch.status)
        assertNull(rejectedLaunch.headers[HttpHeaders.SetCookie])

        val cookie = exchangeTicket()
        assertEquals(HttpStatusCode.Forbidden, client.get("$origin/") {
            header(HttpHeaders.Host, "localhost:${server.port}")
            header(HttpHeaders.Cookie, cookie)
        }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("$origin/") {
            header(HttpHeaders.Cookie, "feed_session=invalid")
        }.status)
        assertHandshakeDenied(HttpStatusCode.Forbidden, origin, cookie, host = "localhost:${server.port}")
        assertHandshakeDenied(HttpStatusCode.Forbidden, "http://localhost:${server.port}", cookie)
        assertHandshakeDenied(HttpStatusCode.Forbidden, null, cookie)
        assertHandshakeDenied(HttpStatusCode.Unauthorized, origin, "feed_session=invalid")
    }

    @Test
    fun exchangesOneTicketExactlyOnceEvenForConcurrentRequests() = withHost {
        assertTrue(server.port in 1..65535)
        val launchEndpoint = "$origin/myfeed-reader-launch"
        val ticket = server.launchUrl.removePrefix("$launchEndpoint?ticket=")
        assertTrue(ticket.matches(Regex("[0-9a-f]{64}")))
        val wrongTicket = (if (ticket[0] == '0') '1' else '0') + ticket.drop(1)
        assertEquals(HttpStatusCode.Forbidden, client.get("$launchEndpoint?ticket=$wrongTicket").status)
        assertEquals(HttpStatusCode.Forbidden, client.get("${server.launchUrl}&ticket=$ticket").status)

        val oldLaunch = client.get("$origin/launch?ticket=$ticket")
        assertEquals(HttpStatusCode.Unauthorized, oldLaunch.status)
        assertNull(oldLaunch.headers[HttpHeaders.SetCookie])

        val exchanges = List(4) { async { client.get(server.launchUrl) } }.awaitAll()
        val cookie = assertLaunchResponse(exchanges.single { it.status == HttpStatusCode.SeeOther })
        assertTrue(cookie != "feed_session=$ticket")
        for (denied in exchanges.filter { it.status != HttpStatusCode.SeeOther } + client.get(server.launchUrl)) {
            assertEquals(HttpStatusCode.Forbidden, denied.status)
            assertNull(denied.headers[HttpHeaders.SetCookie])
        }
        // Subsequent top-level navigations reuse the cookie instead of the launch URL.
        repeat(2) { assertEquals(HttpStatusCode.OK, getResource("/", cookie).status) }
    }

    @Test
    fun streamsAppReaderAndAssetsWithCorrectMimeAndSecurityHeaders() = withHost {
        val cookie = exchangeTicket()
        for ((path, contentType) in assets) {
            val response = getResource(if (path == "index.html") "/" else "/$path", cookie)
            assertEquals(HttpStatusCode.OK, response.status, path)
            assertEquals(contentType, response.headers[HttpHeaders.ContentType], path)
            assertNull(response.headers[HttpHeaders.ContentLength], path)
            assertEquals("chunked", response.headers[HttpHeaders.TransferEncoding], path)
            assertCommonSecurityHeaders(response)
            assertEquals(
                if (path.startsWith("reader/")) readerCsp else
                    "default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self' 'unsafe-inline'; " +
                    "img-src 'self' data: blob:; font-src 'self' data:; connect-src 'self' ws://127.0.0.1:${server.port}; " +
                    "frame-src 'self'; object-src 'none'; base-uri 'self'; frame-ancestors 'none'",
                response.headers["Content-Security-Policy"],
                path,
            )
            assertContentEquals(resourceContent(path).encodeToByteArray(), response.body<ByteArray>(), path)
        }
    }

    @Test
    fun rejectsAmbiguousResourcePathsBeforeOpeningThem() = withHost {
        val cookie = exchangeTicket()
        for (path in listOf(
            "/reader/%2e%2e/index.html",
            "/reader/%00reader.html",
            "/reader%5Creader.html",
            "/reader//reader.html",
            "/reader/%252e%252e/index.html",
        )) {
            assertEquals(HttpStatusCode.BadRequest, getResource(path, cookie).status, path)
        }
        assertEquals(HttpStatusCode.NotFound, getResource("/missing.html", cookie).status)
    }

    @Test
    fun stopClosesActiveWebSocketAndListener() = withHost {
        val cookie = exchangeTicket()
        val socket = client.webSocketSession("ws://127.0.0.1:${server.port}/rpc") {
            header(HttpHeaders.Origin, origin)
            header(HttpHeaders.Cookie, cookie)
        }
        server.stop()
        server.stop()
        assertTrue(socket.incoming.receiveCatching().isClosed)
        assertFailsWith<IOException> { getResource("/", cookie) }
    }

    @Test
    fun callsTypedRpcAndReceivesLocalAndExternalChanges() = withHost {
        val cookie = exchangeTicket()
        val rpc = client.rpc("ws://127.0.0.1:${server.port}/rpc") {
            header(HttpHeaders.Origin, origin)
            header(HttpHeaders.Cookie, cookie)
        }
        try {
            val remote = rpc.withService<FeedReaderService>()
            val first = remote.getFeedSnapshot()
            assertEquals(listOf(articleId), first.items.map { it.id })
            assertEquals(first.items, remote.searchFeeds(FeedQuery(searchKeyword = "search needle")))
            assertTrue(remote.getArticle(articleId).markdownBody.contains("A search needle"))

            val events = Channel<FeedSnapshot>(Channel.UNLIMITED)
            val observer = launch {
                remote.observeChanges().filterIsInstance<FeedChangeEvent.SnapshotUpdated>()
                    .collect { events.send(it.snapshot) }
            }
            suspend fun awaitSnapshot(predicate: (FeedSnapshot) -> Boolean): FeedSnapshot {
                while (true) {
                    val snapshot = events.receive()
                    if (predicate(snapshot)) return snapshot
                }
            }

            try {
                // The repository flow has no replay; wait for delivery before applying one-shot mutations.
                while (events.tryReceive().isFailure) {
                    remote.refreshIndex()
                    delay(20.milliseconds)
                }

                val archived = remote.setArchived(articleId, true)
                assertEquals(FeedStatus.ARCHIVED, archived.status)
                assertEquals(archived, awaitSnapshot { it.facets.archivedCount == 1 }.items.single())
                assertTrue(fs.exists(Path(feed, "archived", articleId)))
                val unread = remote.setArchived(articleId, false)
                assertEquals(FeedStatus.UNREAD, unread.status)
                assertEquals(unread, awaitSnapshot { it.facets.unreadCount == 1 }.items.single())
                assertTrue(fs.exists(Path(feed, articleId)))

                remote.updateReadingProgress(articleId, 1.4)
                assertEquals(1.0, remote.getFeedSnapshot().items.single().readingProgress)
                assertEquals(1.0, remote.getArticle(articleId).summary.readingProgress)
                assertEquals(1.0, ReadingStateStore(state).getReadingProgress(articleId))
                awaitSnapshot { it.items.single().readingProgress == 1.0 }

                assertEquals(AppPreferences(), remote.getPreferences())
                val prefs = AppPreferences(theme = ReaderTheme.DARK, fontSizePx = 40)
                val saved = remote.savePreferences(prefs)
                assertEquals(prefs.copy(fontSizePx = 28), saved)
                assertEquals(saved, remote.getPreferences())
                assertEquals(saved, ReadingStateStore(state).getPreferences())

                for (url in listOf("http://example.test/article", "https://example.test/watch?v=abc&t=12")) {
                    remote.openExternalUrl(url)
                    assertEquals(url, openedUrls.receive())
                }
                assertEquals(
                    "External URL must use HTTP or HTTPS",
                    assertFails { remote.openExternalUrl("file:///tmp/article") }.message,
                )
                assertEquals(
                    "Article ID must not contain path syntax, control characters, or surrounding whitespace",
                    assertFails { remote.getArticle("../outside.md") }.message,
                )
                assertTrue(openedUrls.tryReceive().isFailure)
                assertEquals(articleId, remote.getArticle(articleId).summary.id)

                val externalId = "2026-11-29-external.md"
                writeFile(Path(feed, externalId), "# External file")
                assertEquals("External file", awaitSnapshot { snapshot ->
                    snapshot.items.any { it.id == externalId }
                }.items.single { it.id == externalId }.title)
            } finally {
                observer.cancelAndJoin()
                events.cancel()
            }
        } finally {
            rpc.close()
        }
    }

    private fun withHost(block: suspend HostFixture.() -> Unit) = runBlocking {
        val root = memScoped {
            val template = "/tmp/feedreader-host-test-XXXXXX".cstr.getPointer(this)
            Path(checkNotNull(mkdtemp(template)).toKString())
        }
        try {
            withTimeout(15.seconds) {
                val feed = Path(root, "feed").also(fs::createDirectories)
                val state = Path(root, "state.json")
                writeFile(Path(feed, articleId), "# Sample Article\n\nA search needle")
                val openedUrls = Channel<String>(Channel.UNLIMITED)
                val server = LoopbackFeedServer.start(
                    repository = LocalFeedRepository(feed, ReadingStateStore(state)),
                    externalUrlLauncher = ExternalUrlLauncher { check(openedUrls.trySend(it).isSuccess) },
                    resourceOpener = { key -> if (key in assets) Buffer().apply { writeString(resourceContent(key)) } else null },
                    pollInterval = 40.milliseconds,
                )
                try {
                    val engine = CIO.create()
                    val client = HttpClient(engine) {
                        followRedirects = false
                        installKrpc { serialization { json(FeedJson.instance) } }
                    }
                    try {
                        HostFixture(this, server, client, feed, state, openedUrls).block()
                    } finally {
                        withContext(NonCancellable) {
                            // Drain endpoint jobs before CIO 3.3 Native close() iterates the endpoint map.
                            engine.coroutineContext.job.cancelAndJoin()
                            client.close()
                            engine.close()
                        }
                    }
                } finally {
                    server.stop()
                    openedUrls.cancel()
                }
            }
        } finally {
            deleteTree(root)
        }
    }

    private class HostFixture(
        scope: CoroutineScope,
        val server: LoopbackFeedServer,
        val client: HttpClient,
        val feed: Path,
        val state: Path,
        val openedUrls: Channel<String>,
    ) : CoroutineScope by scope {
        val origin = "http://127.0.0.1:${server.port}"

        suspend fun assertHandshakeDenied(status: HttpStatusCode, requestOrigin: String?, cookie: String? = null, host: String? = null) {
            val failure = assertFailsWith<WebSocketException> {
                client.webSocketSession("ws://127.0.0.1:${server.port}/rpc") {
                    requestOrigin?.let { header(HttpHeaders.Origin, it) }
                    cookie?.let { header(HttpHeaders.Cookie, it) }
                    host?.let { header(HttpHeaders.Host, it) }
                }
            }
            assertTrue(failure.message.orEmpty().endsWith("was ${status.value}"), failure.message)
        }

        suspend fun exchangeTicket(): String = assertLaunchResponse(client.get(server.launchUrl))

        suspend fun getResource(path: String, cookie: String): HttpResponse =
            client.get("$origin$path") { header(HttpHeaders.Cookie, cookie) }
    }

    private companion object {
        val fs = SystemFileSystem
        const val articleId = "2026-11-28-sample.md"
        const val readerCsp =
            "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; " +
                "font-src 'self' data:; connect-src 'none'; object-src 'none'; base-uri 'self'; frame-ancestors 'self'"

        val assets = mapOf(
            "index.html" to "text/html",
            "reader/reader.html" to "text/html",
            "reader/reader.js" to "text/javascript",
            "app.mjs" to "text/javascript",
            "reader/reader.css" to "text/css",
            "app.wasm" to "application/wasm",
            "composeResources/fonts/noto.ttf" to "font/ttf",
            "reader/fonts/katex.woff2" to "font/woff2",
            "reader/logo.svg" to "image/svg+xml",
            "logo.png" to "image/png",
            "metadata.json" to "application/json",
            "notice.txt" to "text/plain",
        )

        fun resourceContent(path: String): String =
            if (path == "index.html") "<html>${"正文".repeat(16_384)}</html>" else "fixture:$path"

        fun assertCommonSecurityHeaders(response: HttpResponse) {
            assertEquals("nosniff", response.headers["X-Content-Type-Options"])
            assertEquals("no-referrer", response.headers["Referrer-Policy"])
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        }

        fun assertLaunchResponse(response: HttpResponse): String {
            assertEquals(HttpStatusCode.SeeOther, response.status)
            assertEquals("/", response.headers[HttpHeaders.Location])
            assertCommonSecurityHeaders(response)
            val cookie = assertNotNull(response.headers.getAll(HttpHeaders.SetCookie)?.singleOrNull())
            assertTrue(cookie.matches(Regex("feed_session=[0-9a-f]{64}; HttpOnly; SameSite=Strict; Path=/")))
            return cookie.substringBefore(';')
        }

        fun writeFile(path: Path, text: String) = fs.sink(path).buffered().use { it.writeString(text) }

        fun deleteTree(path: Path) {
            if (fs.metadataOrNull(path)?.isDirectory == true) fs.list(path).forEach(::deleteTree)
            fs.delete(path, mustExist = false)
        }
    }
}
