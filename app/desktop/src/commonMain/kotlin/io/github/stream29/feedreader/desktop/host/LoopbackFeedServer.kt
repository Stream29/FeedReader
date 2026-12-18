package io.github.stream29.feedreader.desktop.host

import dev.kauri.framework.openEmbeddedResource
import io.github.stream29.feedreader.desktop.storage.DirectoryChangeMonitor
import io.github.stream29.feedreader.desktop.storage.LocalFeedRepository
import io.github.stream29.feedreader.shared.FeedJson
import io.github.stream29.feedreader.shared.FeedReaderService
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLDecodeException
import io.ktor.http.decodeURLPart
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondSource
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.Source
import kotlinx.rpc.krpc.ktor.server.Krpc
import kotlinx.rpc.krpc.ktor.server.rpc
import kotlinx.rpc.krpc.serialization.json.json
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class LoopbackFeedServer private constructor(
    private val server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>,
    private val lifetime: Job,
    val port: Int,
    val launchUrl: String,
) {
    private val stopLock = Mutex()
    private var stopped = false

    suspend fun stop() = withContext(NonCancellable) {
        stopLock.withLock {
            if (!stopped) {
                stopped = true
                try {
                    server.stopSuspend(gracePeriodMillis = 500, timeoutMillis = 2_000)
                } finally {
                    lifetime.cancelAndJoin()
                }
            }
        }
    }

    companion object {
        /** Starts one listener and directory monitor. The caller owns [stop]. */
        suspend fun start(
            repository: LocalFeedRepository,
            externalUrlLauncher: ExternalUrlLauncher = ExternalUrlLauncher(),
            resourceOpener: (String) -> Source? = ::openEmbeddedResource,
            pollInterval: Duration = 2.seconds,
        ): LoopbackFeedServer {
            require(pollInterval.isFinite() && pollInterval.isPositive()) { "Poll interval must be finite and positive" }
            val credentials = SessionCredentials()
            val service = FeedReaderServiceImpl(repository, externalUrlLauncher)
            val lifetime = SupervisorJob()
            val scope = CoroutineScope(Dispatchers.Default + lifetime)
            val server = scope.embeddedServer(CIO, host = loopback, port = 0, watchPaths = emptyList()) {
                configureFeedHost(credentials, service, resourceOpener)
            }
            try {
                server.startSuspend()
                val port = server.engine.resolvedConnectors().single().port
                check(port > 0) { "CIO did not resolve a loopback port" }
                DirectoryChangeMonitor(scope, repository, pollInterval)
                val launchUrl = "http://$loopback:$port$launchPath?ticket=${credentials.ticket}"
                return LoopbackFeedServer(server, lifetime, port, launchUrl)
            } catch (failure: Throwable) {
                withContext(NonCancellable) {
                    runCatching { server.stopSuspend(500, 2_000) }.exceptionOrNull()?.let(failure::addSuppressed)
                    lifetime.cancelAndJoin()
                }
                throw failure
            }
        }
    }
}

private const val loopback = "127.0.0.1"
// Chrome Wayland also uses this path for its window identity; keep it in sync with the desktop entry.
private const val launchPath = "/myfeed-reader-launch"
private const val sessionCookie = "feed_session"

private fun Application.configureFeedHost(
    credentials: SessionCredentials,
    service: FeedReaderService,
    resourceOpener: (String) -> Source?,
) {
    install(Krpc) { serialization { json(FeedJson.instance) } }
    // Run before routing, including before Ktor accepts a WebSocket upgrade.
    intercept(ApplicationCallPipeline.Plugins) {
        val authority = "$loopback:${call.request.local.localPort}"
        val origin = "http://$authority"
        val rawPath = call.request.path()
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("Referrer-Policy", "no-referrer")
        call.response.header(HttpHeaders.CacheControl, "no-store")

        when {
            call.request.headers.getAll(HttpHeaders.Host)?.singleOrNull() != authority ->
                call.respond(HttpStatusCode.Forbidden)
            rawPath == launchPath && call.request.httpMethod == HttpMethod.Get ->
                call.exchangeTicket(credentials)
            !credentials.acceptsSession(call.request.cookies.rawCookies[sessionCookie]) ->
                call.respond(HttpStatusCode.Unauthorized)
            rawPath == "/rpc" -> {
                if (call.request.headers.getAll(HttpHeaders.Origin)?.singleOrNull() == origin) {
                    return@intercept
                }
                call.respond(HttpStatusCode.Forbidden)
            }
            call.request.httpMethod == HttpMethod.Get ->
                call.serveResource(rawPath, authority, resourceOpener)
            else -> call.respond(HttpStatusCode.MethodNotAllowed)
        }
        finish()
    }

    routing {
        rpc("/rpc") { registerService<FeedReaderService> { service } }
    }
}

private suspend fun ApplicationCall.exchangeTicket(credentials: SessionCredentials) {
    val ticket = request.queryParameters.getAll("ticket")?.singleOrNull()
    if (!credentials.consumeTicket(ticket)) {
        respond(HttpStatusCode.Forbidden)
        return
    }
    response.header(HttpHeaders.SetCookie, "$sessionCookie=${credentials.sessionToken}; HttpOnly; SameSite=Strict; Path=/")
    response.header(HttpHeaders.Location, "/")
    respond(HttpStatusCode.SeeOther)
}

private suspend fun ApplicationCall.serveResource(
    rawPath: String,
    authority: String,
    resourceOpener: (String) -> Source?,
) {
    val key = resourceKey(rawPath) ?: return respond(HttpStatusCode.BadRequest)
    val source = resourceOpener(key) ?: return respond(HttpStatusCode.NotFound)
    source.use {
        response.header("Content-Security-Policy", if (key.startsWith("reader/")) readerCsp else appCsp(authority))
        respondSource(it, assetContentType(key))
    }
}

private fun resourceKey(rawPath: String): String? {
    if (rawPath == "/") return "index.html"
    if (!rawPath.startsWith('/')) return null
    val path = try {
        rawPath.drop(1).decodeURLPart()
    } catch (_: URLDecodeException) {
        return null
    }
    // Match the embedder's path alphabet. Reject ambiguous segments instead of resolving them.
    return path.takeIf {
        it.split('/').all { part ->
            part.isNotEmpty() && part != "." && part != ".." && part.all { c ->
                c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "_@.-"
            }
        }
    }
}

private fun assetContentType(path: String): ContentType =
    when (path.substringAfterLast('.', "").lowercase()) {
        "html" -> ContentType.Text.Html
        "js", "mjs" -> ContentType.Text.JavaScript
        "css" -> ContentType.Text.CSS
        "wasm" -> ContentType.Application.Wasm
        "ttf" -> ContentType.Font.Ttf
        "woff" -> ContentType.Font.Woff
        "woff2" -> ContentType.Font.Woff2
        "svg" -> ContentType.Image.SVG
        "png" -> ContentType.Image.PNG
        "jpg", "jpeg" -> ContentType.Image.JPEG
        "webp" -> ContentType.parse("image/webp")
        "ico" -> ContentType.parse("image/vnd.microsoft.icon")
        "json" -> ContentType.Application.Json
        "txt" -> ContentType.Text.Plain
        else -> ContentType.Application.OctetStream
    }

private fun appCsp(authority: String): String =
    "default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self' 'unsafe-inline'; " +
        "img-src 'self' data: blob:; font-src 'self' data:; connect-src 'self' ws://$authority; " +
        "frame-src 'self'; object-src 'none'; base-uri 'self'; frame-ancestors 'none'"

private const val readerCsp =
    "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; " +
        "font-src 'self' data:; connect-src 'none'; object-src 'none'; base-uri 'self'; frame-ancestors 'self'"

@OptIn(ExperimentalAtomicApi::class)
private class SessionCredentials {
    val ticket = secureRandomBytes(32).toHexString()
    val sessionToken = secureRandomBytes(32).toHexString()
    private val ticketConsumed = AtomicBoolean(false)

    fun consumeTicket(candidate: String?): Boolean =
        ticket.matchesSecret(candidate) && ticketConsumed.compareAndSet(expectedValue = false, newValue = true)

    fun acceptsSession(candidate: String?): Boolean =
        ticketConsumed.load() && sessionToken.matchesSecret(candidate)
}

/** Length is public (64 hex characters); for equal lengths visit every character. */
private fun String.matchesSecret(candidate: String?): Boolean {
    if (candidate == null || candidate.length != length) return false
    var difference = 0
    for (i in indices) difference = difference or (this[i].code xor candidate[i].code)
    return difference == 0
}
