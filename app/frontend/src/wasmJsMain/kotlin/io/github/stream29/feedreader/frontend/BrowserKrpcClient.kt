package io.github.stream29.feedreader.frontend

import io.github.stream29.feedreader.shared.FeedJson
import io.github.stream29.feedreader.shared.FeedReaderService
import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js
import io.ktor.websocket.DefaultWebSocketSession
import kotlinx.browser.window
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.rpc.krpc.ktor.client.installKrpc
import kotlinx.rpc.krpc.ktor.client.rpc
import kotlinx.rpc.krpc.serialization.json.json
import kotlinx.rpc.withService

/** Own one client per app shell; close it when the shell leaves composition. */
class BrowserKrpcClient(scope: CoroutineScope) {
    val viewModel = FeedReaderViewModel(scope, ::openBrowserSession)
    val connectionState: Flow<FeedConnectionState> =
        viewModel.state.map { it.connectionState }.distinctUntilChanged()

    fun close() = viewModel.close()
}

private suspend fun openBrowserSession(useService: suspend (FeedReaderService) -> Unit) {
    val location = window.location
    val scheme = if (location.protocol == "https:") "wss" else "ws"
    // The browser supplies the same-origin HttpOnly session cookie and Origin on upgrade.
    val client = HttpClient(Js) {
        installKrpc { serialization { json(FeedJson.instance) } }
    }
    try {
        // kRPC is cold; the ViewModel bounds the first requests, including the handshake.
        val rpc = client.rpc("$scheme://${location.host}/rpc")
        try {
            coroutineScope {
                // On Wasm the socket can close while the kRPC event stream is still suspended.
                // Wait alongside the first request: it opens the socket lazily.
                val watcher = launch {
                    val socket = rpc.webSocketSession.await()
                    check(socket is DefaultWebSocketSession)
                    socket.closeReason.join()
                    this@coroutineScope.cancel("FeedReader WebSocket closed")
                }
                try {
                    useService(rpc.withService<FeedReaderService>())
                } finally {
                    watcher.cancel()
                }
            }
        } finally {
            rpc.close()
        }
    } finally {
        client.cancel()
        client.close()
    }
}
