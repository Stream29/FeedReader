@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.feedreader.desktop.cli

import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.io.files.Path
import platform.windows.*

internal actual fun cliEnvironment(name: String): String? = memScoped {
    val capacity = GetEnvironmentVariableW(name, null, 0u)
    if (capacity == 0u) return null
    val value = allocArray<UShortVar>(capacity.toInt())
    val length = GetEnvironmentVariableW(name, value, capacity)
    if (length in 1u until capacity) value.toKString() else null
}

internal actual fun cliHomeDirectory(): String? = cliEnvironment("HOME") ?: cliEnvironment("USERPROFILE")

internal actual fun requireReadableFeedDirectory(path: Path) {
    val name = path.toString()
    val attributes = GetFileAttributesW(name)
    check(attributes != INVALID_FILE_ATTRIBUTES && attributes and FILE_ATTRIBUTE_DIRECTORY.toUInt() != 0u) {
        "Feed directory '$path' does not exist or is not a directory."
    }
    val handle = CreateFileW(
        name, FILE_LIST_DIRECTORY.toUInt(), (FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE).toUInt(),
        null, OPEN_EXISTING.toUInt(), FILE_FLAG_BACKUP_SEMANTICS.toUInt(), null,
    )
    check(handle != null && handle != INVALID_HANDLE_VALUE) {
        "Cannot read feed directory '$path' (Windows error ${GetLastError()})."
    }
    CloseHandle(handle)
}
