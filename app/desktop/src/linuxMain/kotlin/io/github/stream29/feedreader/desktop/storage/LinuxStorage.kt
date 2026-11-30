@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.feedreader.desktop.storage

import io.github.stream29.feedreader.desktop.storage.interop.*
import kotlinx.cinterop.*
import kotlinx.io.files.Path
import platform.posix.getenv
import platform.posix.stat

internal actual fun stat.fileStamp() =
    FileStamp(st_size, st_mtim.tv_sec * 1_000_000_000 + st_mtim.tv_nsec)

internal actual fun openAt(directory: Int, name: String, flags: Int): Int = feed_open_at(directory, name, flags)
internal actual fun makeDirectoryAt(directory: Int, name: String): Int = feed_mkdir_at(directory, name)
internal actual fun renameWithoutReplacing(from: Int, to: Int, id: String): Int = feed_rename_noreplace(from, to, id)

internal actual fun stampAt(directory: Int, id: String): FileStamp? = memScoped {
    val stamp = alloc<FeedFileStamp>()
    when (feed_stamp_at(directory, id, stamp.ptr)) {
        1 -> FileStamp(stamp.size, stamp.modified_nanos)
        0 -> null
        else -> throw posixError("Cannot inspect '$id'")
    }
}

internal actual fun defaultStatePath(): Path {
    val data = getenv("XDG_DATA_HOME")?.toKString()?.takeIf { it.startsWith('/') }
        ?: "${homeDirectory()}/.local/share"
    return Path(data, "FeedReader", "state.json")
}
