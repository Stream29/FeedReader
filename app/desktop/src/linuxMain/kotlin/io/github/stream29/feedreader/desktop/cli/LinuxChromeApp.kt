@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.feedreader.desktop.cli

import io.github.stream29.feedreader.desktop.cli.chrome.feed_chrome_remove_profile
import io.github.stream29.feedreader.desktop.cli.chrome.feed_chrome_start
import io.github.stream29.feedreader.desktop.cli.chrome.feed_chrome_wait
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.delay
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import platform.posix.X_OK
import platform.posix.access
import platform.posix.chmod
import platform.posix.close
import platform.posix.mkdtemp

internal actual suspend fun runChromeApp(url: String, stopRequested: () -> Boolean) =
    LinuxChromeApp.run(url, stopRequested)

internal object LinuxChromeApp {
    private const val missingChrome =
        "Chrome executable not found. Install Chrome or Chromium, check FEEDREADER_CHROME, or use 'feed app --engine=system'."
    private val candidates = listOf("google-chrome", "google-chrome-stable", "chromium", "chromium-browser")

    suspend fun run(
        url: String,
        stopRequested: () -> Boolean,
        executable: String? = cliEnvironment("FEEDREADER_CHROME")?.takeIf { it.isNotBlank() },
    ) {
        if (stopRequested()) return
        val profile = memScoped {
            mkdtemp("/tmp/feed-app-chrome-XXXXXX".cstr.getPointer(this))?.toKString()
                ?: error("Cannot create a private Chrome profile.")
        }
        var primary: Throwable? = null
        try {
            check(chmod(profile, 0x1c0.convert()) == 0) { "Cannot set permissions on the private Chrome profile." }
            val program = (executable?.let(::listOf) ?: candidates).firstNotNullOfOrNull(::findExecutable)
                ?: error(missingChrome)
            val args = listOf(
                program, "--user-data-dir=$profile", "--no-first-run", "--no-default-browser-check",
                "--disable-background-mode", "--ozone-platform-hint=auto", "--window-size=1360,880",
                "--class=io.github.stream29.FeedReader", "--app=$url",
            )
            val wayland = needsWaylandHint(
                cliEnvironment("WAYLAND_DISPLAY"), cliEnvironment("DISPLAY"), cliEnvironment("XDG_SESSION_TYPE"),
            )
            val (pid, stopFd) = memScoped {
                val guard = alloc<IntVar>()
                val stop = alloc<IntVar>()
                val argv = allocArray<CPointerVar<ByteVar>>(args.size + 1)
                args.forEachIndexed { index, arg -> argv[index] = arg.cstr.getPointer(this) }
                argv[args.size] = null
                val error = feed_chrome_start(argv, if (wayland) 1 else 0, guard.ptr, stop.ptr)
                check(error == 0) { "Cannot start the Chrome process guard (system error $error)." }
                guard.value to stop.value
            }
            var status = -1
            try {
                while (!stopRequested()) {
                    status = feed_chrome_wait(pid, 0)
                    if (status != -1) break
                    delay(50)
                }
                when (status) {
                    -1, 0 -> Unit
                    -2 -> error("Cannot wait for the Chrome process guard.")
                    125 -> error("Cannot initialize the isolated Chrome process.")
                    126 -> error("Cannot execute Chrome. Check FEEDREADER_CHROME or use 'feed app --engine=system'.")
                    127 -> error(missingChrome)
                    else -> error("Chrome application exited with status $status.")
                }
            } finally {
                close(stopFd)
                if (status == -1) check(feed_chrome_wait(pid, 1) >= 0) { "Cannot reap the Chrome process guard." }
            }
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            if (feed_chrome_remove_profile(profile) != 0) {
                val failure = IllegalStateException("Cannot remove the private Chrome profile.")
                if (primary == null) throw failure else primary.addSuppressed(failure)
            }
        }
    }

    private fun findExecutable(name: String): String? {
        val paths = if ('/' in name) sequenceOf(name) else {
            (cliEnvironment("PATH") ?: "/usr/bin:/bin").splitToSequence(':')
                .map { "${it.ifEmpty { "." }}/$name" }
        }
        return paths.firstOrNull {
            SystemFileSystem.metadataOrNull(Path(it))?.isRegularFile == true && access(it, X_OK) == 0
        }
    }

    internal fun needsWaylandHint(wayland: String?, display: String?, sessionType: String?) =
        !wayland.isNullOrBlank() && display.isNullOrBlank() && sessionType.isNullOrBlank()
}
