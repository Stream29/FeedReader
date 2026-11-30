package io.github.stream29.feedreader.frontend

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.ComposeViewport

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    ComposeViewport {
        val scope = rememberCoroutineScope()
        val client = remember(scope) { BrowserKrpcClient(scope) }
        DisposableEffect(client) { onDispose(client::close) }
        FeedReaderApp(client.viewModel)
    }
}
