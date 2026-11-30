@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.feedreader.desktop.cli

import io.github.stream29.feedreader.desktop.storage.posixError
import kotlinx.cinterop.toKString
import kotlinx.io.files.Path
import platform.posix.X_OK
import platform.posix.access
import platform.posix.closedir
import platform.posix.getenv
import platform.posix.opendir

internal actual fun cliEnvironment(name: String): String? = getenv(name)?.toKString()

internal actual fun cliHomeDirectory(): String? = cliEnvironment("HOME")

internal actual fun requireReadableFeedDirectory(path: Path) {
    val name = path.toString()
    val stream = opendir(name) ?: throw posixError("Cannot read feed directory '$path'")
    closedir(stream)
    if (access(name, X_OK) != 0) throw posixError("Cannot access entries in feed directory '$path'")
}
