@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.feedreader.desktop.storage

import io.github.stream29.feedreader.desktop.storage.interop.feed_open_at
import kotlinx.cinterop.*
import kotlinx.io.files.Path
import platform.posix.*

internal actual fun stat.fileStamp() =
    FileStamp(st_size, st_mtimespec.tv_sec * 1_000_000_000 + st_mtimespec.tv_nsec)

internal actual fun renameWithoutReplacing(from: Int, to: Int, id: String): Int =
    renameatx_np(from, id, to, id, RENAME_EXCL.toUInt())

internal actual fun openAt(directory: Int, name: String, flags: Int): Int = feed_open_at(directory, name, flags)
internal actual fun makeDirectoryAt(directory: Int, name: String): Int = mkdirat(directory, name, 0x1EDu)

internal actual fun stampAt(directory: Int, id: String): FileStamp? = memScoped {
    val stat = alloc<stat>()
    if (fstatat(directory, id, stat.ptr, AT_SYMLINK_NOFOLLOW) != 0) {
        if (errno == ENOENT) return null
        throw posixError("Cannot inspect '$id'")
    }
    stat.takeIf { it.isRegular() }?.fileStamp()
}

internal actual fun defaultStatePath(): Path =
    Path(homeDirectory(), "Library", "Application Support", "FeedReader", "state.json")
