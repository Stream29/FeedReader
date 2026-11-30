package io.github.stream29.feedreader.desktop.cli

internal actual suspend fun runChromeApp(url: String, stopRequested: () -> Boolean) {
    error("Chrome app mode is only supported on Linux. Use 'feed app --engine=system'.")
}

internal actual fun configureNativeWindowIdentity() = Unit
