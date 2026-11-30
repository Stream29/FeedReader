package io.github.stream29.feedreader.frontend

import io.github.stream29.feedreader.shared.FeedReaderService
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal typealias OpenFeedSession = suspend (useService: suspend (FeedReaderService) -> Unit) -> Unit

internal suspend fun reconnectFeed(
    openSession: OpenFeedSession,
    onState: (FeedConnectionState) -> Unit,
    useService: suspend (FeedReaderService, onReady: () -> Unit) -> Unit,
) {
    var backoffMs = 500L
    while (true) {
        currentCoroutineContext().ensureActive()
        onState(FeedConnectionState.Connecting)
        val reason = try {
            openSession { service ->
                useService(service) {
                    backoffMs = 500L
                    onState(FeedConnectionState.Connected)
                }
            }
            "连接已关闭"
        } catch (failure: Exception) {
            // A transport cancellation or timeout is retryable; cancellation by the UI owner is not.
            currentCoroutineContext().ensureActive()
            failure.message?.takeIf(String::isNotBlank) ?: "无法连接到 FeedReader 宿主"
        }
        onState(FeedConnectionState.Disconnected(reason))
        delay(backoffMs)
        backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
    }
}
