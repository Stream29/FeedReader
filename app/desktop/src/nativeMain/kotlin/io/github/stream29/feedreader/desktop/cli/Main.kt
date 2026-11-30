@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package io.github.stream29.feedreader.desktop.cli

import dev.kauri.framework.WebViewWindow
import dev.kauri.framework.openEmbeddedResource
import io.github.stream29.feedreader.desktop.cli.interop.feed_cli_install_shutdown_handlers
import io.github.stream29.feedreader.desktop.cli.interop.feed_cli_shutdown_requested
import io.github.stream29.feedreader.desktop.host.ExternalUrlLauncher
import io.github.stream29.feedreader.desktop.host.LoopbackFeedServer
import io.github.stream29.feedreader.desktop.storage.LocalFeedRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import platform.posix.fflush
import platform.posix.fputs
import platform.posix.stderr
import platform.posix.stdout
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val command = try {
        parseFeedCommand(args.asList())
    } catch (failure: IllegalArgumentException) {
        fputs("feed: ${failure.message}\n$usage\n", stderr)
        exitProcess(2)
    }
    try {
        when (command) {
            FeedCommand.Help -> println(
                "$usage\n\n--feed-dir=<dir> is also accepted. Without it, use MYFEED_DIR, the MyFeed " +
                    "checkout's ./resources, or \$HOME/ACodeSpace/push/MyFeed/resources.\n" +
                    "--engine <chrome|system> is also accepted. Linux defaults to chrome; other platforms default to system.\n" +
                    "--no-open skips opening the browser at startup. Press Ctrl+C to stop web mode.",
            )
            FeedCommand.Licenses -> printLicenses()
            is FeedCommand.Serve -> serve(command)
        }
    } catch (failure: Exception) {
        fputs("feed: ${failure.message ?: "Operation failed."}\n", stderr)
        exitProcess(1)
    }
}

private fun printLicenses() {
    val required = listOf(
        "third-party/kauri/NOTICE.md",
        "third-party/kauri/LICENSE-WebView2-SDK.txt",
        "third-party/fonts/OFL-NotoFonts.txt",
        "third-party/reader/THIRD-PARTY-NOTICES.txt",
    )
    // Check the whole required set before writing anything to stdout.
    val licenses = required.associateWith { path ->
        val text = openEmbeddedResource(path)?.use { it.readString() }
        check(!text.isNullOrBlank()) { "Missing or empty embedded license: $path" }
        text
    }.toMutableMap()
    val webpackLicense = "feedreader.js.LICENSE.txt"
    openEmbeddedResource(webpackLicense)?.use { licenses[webpackLicense] = it.readString() }

    for ((path, text) in licenses) {
        println("=== $path ===")
        print(text)
        if (!text.endsWith('\n')) println()
        println()
    }
}

private fun serve(command: FeedCommand.Serve) {
    val feedDir = resolveFeedDirectory(
        explicit = command.feedDir,
        myFeedDir = cliEnvironment("MYFEED_DIR"),
        cwd = Path("."),
        home = cliHomeDirectory(),
        isDirectory = { SystemFileSystem.metadataOrNull(it)?.isDirectory == true },
        isFile = { SystemFileSystem.metadataOrNull(it)?.isRegularFile == true },
    ) ?: error("Cannot locate MyFeed resources: HOME is unset. Set MYFEED_DIR or pass --feed-dir <dir>.")
    requireReadableFeedDirectory(feedDir)

    runBlocking {
        val server = LoopbackFeedServer.start(LocalFeedRepository(feedDir))
        try {
            // Ktor Native installs its own process handler during start. Once the listener
            // is ready, let the CLI handle signals so it can also close the window or wake web mode.
            val signalError = feed_cli_install_shutdown_handlers()
            check(signalError == 0) { "Cannot install shutdown handlers (system error $signalError)." }
            when (command) {
                is FeedCommand.App -> when (command.engine) {
                    AppEngine.CHROME -> runChromeApp(server.launchUrl, ::shutdownRequested)
                    AppEngine.SYSTEM -> runWindow(server.launchUrl)
                }
                is FeedCommand.Web -> {
                    println("FeedReader web ready: ${server.launchUrl}")
                    fflush(stdout)
                    if (!command.noOpen && !shutdownRequested()) {
                        try {
                            ExternalUrlLauncher().open(server.launchUrl)
                        } catch (failure: IOException) {
                            fputs("feed: ${failure.message}; open the printed URL manually.\n", stderr)
                        }
                    }
                    awaitShutdown()
                }
            }
        } finally {
            server.stop()
        }
    }
}

private suspend fun runWindow(url: String) = coroutineScope {
    configureNativeWindowIdentity()
    val window = WebViewWindow(url = url, title = desktopApplicationName)
    // Only an ordinary worker calls Kauri's thread-safe, idempotent requestClose().
    val watcher = launch(Dispatchers.Default) {
        awaitShutdown()
        window.requestClose()
    }
    try {
        window.run() // Stay on the runBlocking caller, the process main thread.
    } finally {
        watcher.cancelAndJoin()
    }
}

private fun shutdownRequested(): Boolean = feed_cli_shutdown_requested() != 0

private suspend fun awaitShutdown() {
    while (!shutdownRequested()) delay(50)
}

internal expect fun cliEnvironment(name: String): String?
internal expect fun cliHomeDirectory(): String?
internal expect fun requireReadableFeedDirectory(path: Path)
internal expect suspend fun runChromeApp(url: String, stopRequested: () -> Boolean)
internal expect fun configureNativeWindowIdentity()

internal const val desktopApplicationName = "MyFeed Reader"
