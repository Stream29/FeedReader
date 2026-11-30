package io.github.stream29.feedreader.desktop.storage

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A child of the host scope. Snapshot events are published by the repository in revision order. */
class DirectoryChangeMonitor(
    scope: CoroutineScope,
    repository: LocalFeedRepository,
    pollInterval: Duration = 2.seconds,
    onPollFailure: (IOException) -> Unit = {},
) {
    init {
        require(pollInterval.isFinite() && pollInterval.isPositive()) { "Poll interval must be finite and positive" }
    }

    private val job: Job = scope.launch {
        while (isActive) {
            delay(pollInterval)
            try {
                repository.refreshIfChanged()
            } catch (failure: IOException) {
                // The directory can be briefly unavailable during an external rename or remount.
                onPollFailure(failure)
            }
        }
    }

    suspend fun stop() = job.cancelAndJoin()
}
