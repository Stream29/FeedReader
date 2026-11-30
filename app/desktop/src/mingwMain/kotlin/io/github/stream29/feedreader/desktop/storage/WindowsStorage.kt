@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.feedreader.desktop.storage

import io.github.stream29.feedreader.shared.FeedStatus
import kotlinx.cinterop.*
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.readString
import platform.windows.*
import kotlin.uuid.Uuid

private const val extendedPathPrefix = "\\\\?\\"
private const val uncPathPrefix = "\\\\?\\UNC\\"
private val shareReadWrite = (FILE_SHARE_READ or FILE_SHARE_WRITE).toUInt()
private val directoryAttribute = FILE_ATTRIBUTE_DIRECTORY.toUInt()
private val reparseAttribute = FILE_ATTRIBUTE_REPARSE_POINT.toUInt()
private val excludedArticleAttributes = directoryAttribute or reparseAttribute or FILE_ATTRIBUTE_HIDDEN.toUInt()

internal actual class NativeFeedDirectory actual constructor(path: String) {
    private val root = canonicalDirectory(path).trimEnd('\\')
    private val volume = volumeRoot(root)
    private val components = root.removePrefix(volume.trimEnd('\\')).split('\\').filter(String::isNotEmpty)
    actual val name: String = root.substringAfterLast('\\')

    actual fun scan(): Map<ArticleLocation, FileStamp> = withRoot {
        buildMap {
            scanDirectory(root, FeedStatus.UNREAD, this)
            withArchive { scanDirectory(it, FeedStatus.ARCHIVED, this) }
        }
    }

    actual fun read(location: ArticleLocation): ArticleFile? {
        val id = windowsArticleId(location.id)
        return withRoot {
            when (location.status) {
                FeedStatus.UNREAD -> readArticle(root, id)
                FeedStatus.ARCHIVED -> withArchive { readArticle(it, id) }
            }
        }
    }

    actual fun setArchived(id: String, archived: Boolean): Boolean {
        windowsArticleId(id)
        return withRoot {
            if (archived) {
                withArticle(root, id, DELETE.toUInt()) { handle, _ ->
                    val archive = child(root, archiveDirectoryName)
                    if (CreateDirectoryW(archive, null) == 0 && GetLastError() != ERROR_ALREADY_EXISTS.toUInt()) {
                        throw windowsError("Cannot create archived directory")
                    }
                    withArchive { move(handle, it, id, FeedStatus.ARCHIVED) }
                        ?: throw IOException("Cannot archive '$id': archived is not a real directory")
                } ?: if (withArchive { withArticle(it, id) { _, _ -> true } } == true) false else throw missingArticle(id)
            } else {
                withArchive { archive ->
                    withArticle(archive, id, DELETE.toUInt()) { handle, _ -> move(handle, root, id, FeedStatus.UNREAD) }
                } ?: if (withArticle(root, id) { _, _ -> true } == true) false else throw missingArticle(id)
            }
        }
    }

    // Keep all canonical parent directories open without FILE_SHARE_DELETE during path-based calls.
    // On Windows this prevents a checked parent from being swapped for a junction or symlink.
    private inline fun <T> withRoot(block: () -> T): T {
        val handles = mutableListOf<HANDLE>()
        try {
            var current = volume
            handles.add(openDirectory(current) ?: throw IOException("Invalid feed volume '$current'"))
            for (component in components) {
                current = child(current, component)
                handles.add(openDirectory(current) ?: throw IOException("Invalid feed directory '$current'"))
            }
            return block()
        } finally {
            handles.asReversed().forEach { CloseHandle(it) }
        }
    }

    private inline fun <T> withArchive(block: (String) -> T): T? {
        val path = child(root, archiveDirectoryName)
        val handle = openDirectory(path) ?: return null
        return try {
            block(path)
        } finally {
            CloseHandle(handle)
        }
    }
}

private fun windowsArticleId(id: String): String = requireVisibleArticleId(id).also {
    require(it.none { ch -> ch in "*?<>|\"" }) { "Article ID contains invalid Windows filename characters" }
}

private fun child(parent: String, name: String) = "${parent.trimEnd('\\')}\\$name"

private fun volumeRoot(path: String): String {
    if (path.startsWith(uncPathPrefix, ignoreCase = true)) {
        val components = path.drop(uncPathPrefix.length).split('\\', limit = 3)
        if (components.size >= 2 && components[0].isNotEmpty() && components[1].isNotEmpty()) {
            return "$uncPathPrefix${components[0]}\\${components[1]}\\"
        }
    } else if (path.startsWith(extendedPathPrefix) && path.getOrNull(5) == ':' &&
        (path.length == 6 || path[6] == '\\')
    ) {
        return path.take(6) + "\\"
    }
    throw IOException("Unsupported Windows feed directory path '$path'")
}

private fun canonicalDirectory(path: String): String {
    require(path.isNotBlank() && '\u0000' !in path) { "Invalid feed directory" }
    val handle = CreateFileW(path, 0u, shareReadWrite, null, OPEN_EXISTING.toUInt(), FILE_FLAG_BACKUP_SEMANTICS.toUInt(), null)
    if (handle == null || handle == INVALID_HANDLE_VALUE) throw windowsError("Cannot resolve feed directory '$path'")
    return try {
        finalPath(handle)
    } finally {
        CloseHandle(handle)
    }
}

private fun finalPath(handle: HANDLE): String = memScoped {
    val capacity = GetFinalPathNameByHandleW(handle, null, 0u, 0u)
    if (capacity == 0u) throw windowsError("Cannot normalize file path")
    val name = allocArray<UShortVar>(capacity.toInt())
    val length = GetFinalPathNameByHandleW(handle, name, capacity, 0u)
    if (length == 0u || length >= capacity) throw windowsError("Cannot normalize file path")
    name.toKString()
}

private fun openDirectory(path: String): HANDLE? = memScoped {
    val flags = (FILE_FLAG_BACKUP_SEMANTICS or FILE_FLAG_OPEN_REPARSE_POINT).toUInt()
    val access = (FILE_LIST_DIRECTORY or FILE_READ_ATTRIBUTES).toUInt()
    val handle = CreateFileW(path, access, shareReadWrite, null, OPEN_EXISTING.toUInt(), flags, null)
    if (handle == null || handle == INVALID_HANDLE_VALUE) {
        val code = GetLastError()
        if (isMissing(code) || code == ERROR_DIRECTORY.toUInt()) return null
        throw windowsError("Cannot open directory '$path'", code)
    }
    var valid = false
    try {
        val info = alloc<BY_HANDLE_FILE_INFORMATION>()
        if (GetFileInformationByHandle(handle, info.ptr) == 0) throw windowsError("Cannot inspect directory '$path'")
        valid = info.dwFileAttributes and (directoryAttribute or reparseAttribute) == directoryAttribute
        if (valid) handle else null
    } finally {
        if (!valid) CloseHandle(handle)
    }
}

private fun scanDirectory(path: String, status: FeedStatus, result: MutableMap<ArticleLocation, FileStamp>) = memScoped {
    val entry = alloc<WIN32_FIND_DATAW>()
    val search = FindFirstFileW(child(path, "*"), entry.ptr)
    if (search == INVALID_HANDLE_VALUE) {
        val code = GetLastError()
        if (code == ERROR_FILE_NOT_FOUND.toUInt()) return
        throw windowsError("Cannot list '$path'", code)
    }
    try {
        do {
            val id = entry.cFileName.toKString()
            if (entry.dwFileAttributes and excludedArticleAttributes == 0u && isVisibleArticleId(id)) {
                result[ArticleLocation(status, id)] = stamp(entry.nFileSizeHigh, entry.nFileSizeLow, entry.ftLastWriteTime)
            }
        } while (FindNextFileW(search, entry.ptr) != 0)
        val code = GetLastError()
        if (code != ERROR_NO_MORE_FILES.toUInt()) throw windowsError("Cannot list '$path'", code)
    } finally {
        FindClose(search)
    }
}

private inline fun <T> withArticle(
    directory: String,
    id: String,
    access: UInt = 0u,
    block: (HANDLE, FileStamp) -> T,
): T? = memScoped {
    val path = child(directory, id)
    val handle = CreateFileW(
        path, access, shareReadWrite, null, OPEN_EXISTING.toUInt(),
        (FILE_FLAG_OPEN_REPARSE_POINT or FILE_FLAG_BACKUP_SEMANTICS).toUInt(), null,
    )
    if (handle == null || handle == INVALID_HANDLE_VALUE) {
        val code = GetLastError()
        if (isMissing(code)) return null
        throw windowsError("Cannot open article '$id'", code)
    }
    try {
        val info = alloc<BY_HANDLE_FILE_INFORMATION>()
        if (GetFileInformationByHandle(handle, info.ptr) == 0) throw windowsError("Cannot inspect article '$id'")
        if (info.dwFileAttributes and excludedArticleAttributes != 0u || GetFileType(handle) != FILE_TYPE_DISK.toUInt()) {
            return null
        }
        // Reject path aliases (e.g. an 8.3 short name) so IDs are the actual filenames.
        if (finalPath(handle).substringAfterLast('\\') != id) return null
        block(handle, stamp(info.nFileSizeHigh, info.nFileSizeLow, info.ftLastWriteTime))
    } finally {
        CloseHandle(handle)
    }
}

private fun readArticle(directory: String, id: String): ArticleFile? =
    withArticle(directory, id, GENERIC_READ.toUInt()) { handle, stamp ->
        memScoped {
            val buffer = Buffer()
            val chunk = ByteArray(16 * 1024)
            val count = alloc<DWORDVar>()
            chunk.usePinned { pinned ->
                while (true) {
                    if (ReadFile(handle, pinned.addressOf(0), chunk.size.toUInt(), count.ptr, null) == 0) {
                        throw windowsError("Cannot read article '$id'")
                    }
                    if (count.value == 0u) break
                    buffer.write(chunk, endIndex = count.value.toInt())
                }
            }
            ArticleFile(stamp, buffer.readString())
        }
    }

private fun move(handle: HANDLE, directory: String, id: String, target: FeedStatus): Boolean = memScoped {
    val destination = child(directory, id)
    if (GetFileAttributesW(destination) != INVALID_FILE_ATTRIBUTES) throw ArchiveConflictException(id, target)

    // Rename the exact validated source handle, not another file swapped into its old name.
    val size = sizeOf<FILE_RENAME_INFO>().toInt() + 2 * (destination.length + 1)
    val info = allocArray<ULongVar>((size + 7) / 8).reinterpret<FILE_RENAME_INFO>().pointed
    info.ReplaceIfExists = 0u
    info.RootDirectory = null
    info.FileNameLength = (destination.length * 2).toUInt()
    for (i in destination.indices) info.FileName[i] = destination[i].code.toUShort()
    info.FileName[destination.length] = 0u
    if (SetFileInformationByHandle(handle, FILE_INFO_BY_HANDLE_CLASS.FileRenameInfo, info.ptr, size.toUInt()) == 0) {
        val code = GetLastError()
        if (code == ERROR_ALREADY_EXISTS.toUInt() || code == ERROR_FILE_EXISTS.toUInt() ||
            GetFileAttributesW(destination) != INVALID_FILE_ATTRIBUTES
        ) throw ArchiveConflictException(id, target)
        throw windowsError("Cannot move '$id' to $target", code)
    }
    true
}

private fun stamp(highSize: UInt, lowSize: UInt, time: FILETIME): FileStamp {
    val ticksSince1601 = (time.dwHighDateTime.toLong() shl 32) or time.dwLowDateTime.toLong()
    val nanos = (ticksSince1601 - 116_444_736_000_000_000L) * 100
    return FileStamp((highSize.toLong() shl 32) or lowSize.toLong(), nanos)
}

private fun isMissing(code: UInt) = code == ERROR_FILE_NOT_FOUND.toUInt() || code == ERROR_PATH_NOT_FOUND.toUInt()
private fun windowsError(message: String, code: UInt = GetLastError()) = IOException("$message (Windows error $code)")

internal actual fun defaultStatePath(): Path = memScoped {
    val capacity = GetEnvironmentVariableW("LOCALAPPDATA", null, 0u)
    check(capacity > 0u) { "LOCALAPPDATA is not set; pass an explicit state path" }
    val value = allocArray<UShortVar>(capacity.toInt())
    val length = GetEnvironmentVariableW("LOCALAPPDATA", value, capacity)
    check(length in 1u until capacity) { "Cannot read LOCALAPPDATA; pass an explicit state path" }
    Path(value.toKString(), "FeedReader", "state.json")
}

internal actual fun atomicWriteState(path: Path, bytes: ByteArray) = memScoped {
    val temporary = "$path.tmp-${Uuid.random()}"
    val handle = CreateFileW(temporary, GENERIC_WRITE.toUInt(), 0u, null, CREATE_NEW.toUInt(), 0u, null)
    if (handle == INVALID_HANDLE_VALUE) throw windowsError("Cannot create temporary state file")
    var open = true
    var replaced = false
    try {
        val count = alloc<DWORDVar>()
        bytes.usePinned { pinned ->
            var offset = 0
            while (offset < bytes.size) {
                if (WriteFile(handle, pinned.addressOf(offset), (bytes.size - offset).toUInt(), count.ptr, null) == 0 ||
                    count.value == 0u
                ) throw windowsError("Cannot write state")
                offset += count.value.toInt()
            }
        }
        if (FlushFileBuffers(handle) == 0) throw windowsError("Cannot flush state")
        open = false
        if (CloseHandle(handle) == 0) throw windowsError("Cannot close state")
        if (MoveFileExW(temporary, path.toString(), (MOVEFILE_REPLACE_EXISTING or MOVEFILE_WRITE_THROUGH).toUInt()) == 0) {
            throw windowsError("Cannot replace state '$path'")
        }
        replaced = true
    } finally {
        if (open) CloseHandle(handle)
        if (!replaced) DeleteFileW(temporary)
    }
}
