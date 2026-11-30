@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.feedreader.desktop.storage

import io.github.stream29.feedreader.shared.FeedStatus
import kotlinx.cinterop.*
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.readString
import platform.posix.*

private val directoryFlags = O_RDONLY or O_DIRECTORY or O_NOFOLLOW or O_CLOEXEC

internal actual class NativeFeedDirectory actual constructor(path: String) {
    private val root: String = canonicalPath(path)
    actual val name: String = root.substringAfterLast('/').ifEmpty { "/" }

    actual fun scan(): Map<ArticleLocation, FileStamp> = withRoot { rootFd ->
        buildMap {
            scanDirectory(rootFd, FeedStatus.UNREAD, this)
            withArchive(rootFd) { scanDirectory(it, FeedStatus.ARCHIVED, this) }
        }
    }

    actual fun read(location: ArticleLocation): ArticleFile? {
        requireVisibleArticleId(location.id)
        return withRoot { rootFd ->
            when (location.status) {
                FeedStatus.UNREAD -> readArticle(rootFd, location.id)
                FeedStatus.ARCHIVED -> withArchive(rootFd) { readArticle(it, location.id) }
            }
        }
    }

    actual fun setArchived(id: String, archived: Boolean): Boolean {
        requireVisibleArticleId(id)
        return withRoot { rootFd ->
            if (archived) {
                if (stampAt(rootFd, id) == null) {
                    if (withArchive(rootFd) { stampAt(it, id) } != null) return@withRoot false
                    throw missingArticle(id)
                }
                if (makeDirectoryAt(rootFd, archiveDirectoryName) != 0 && errno != EEXIST) {
                    throw posixError("Cannot create archived directory")
                }
                withArchive(rootFd) { move(rootFd, it, id, FeedStatus.ARCHIVED) }
                    ?: throw IOException("Cannot archive '$id': archived is not a real directory")
            } else {
                val moved = withArchive(rootFd) {
                    if (stampAt(it, id) == null) null else move(it, rootFd, id, FeedStatus.UNREAD)
                }
                moved ?: if (stampAt(rootFd, id) != null) false else throw missingArticle(id)
            }
        }
    }

    // Open each canonical component without following links, then address children relative to
    // directory descriptors. Replacing a checked path with a symlink cannot redirect the operation.
    private inline fun <T> withRoot(block: (Int) -> T): T {
        var fd = open("/", directoryFlags)
        if (fd < 0) throw posixError("Cannot open filesystem root")
        try {
            for (component in root.split('/').filter(String::isNotEmpty)) {
                val next = openAt(fd, component, directoryFlags)
                if (next < 0) throw posixError("Cannot open feed directory '$root'")
                close(fd)
                fd = next
            }
            return block(fd)
        } finally {
            close(fd)
        }
    }

    private inline fun <T> withArchive(rootFd: Int, block: (Int) -> T): T? {
        val fd = openAt(rootFd, archiveDirectoryName, directoryFlags)
        if (fd < 0) {
            val code = errno
            if (code == ENOENT || code == ENOTDIR || code == ELOOP) return null
            throw posixError("Cannot open archived directory", code)
        }
        try {
            return block(fd)
        } finally {
            close(fd)
        }
    }
}

private fun canonicalPath(path: String): String {
    require(path.isNotBlank() && '\u0000' !in path) { "Invalid feed directory" }
    val resolved = realpath(path, null) ?: throw posixError("Cannot resolve feed directory '$path'")
    return try {
        resolved.toKString()
    } finally {
        free(resolved)
    }
}

private fun scanDirectory(fd: Int, status: FeedStatus, result: MutableMap<ArticleLocation, FileStamp>) {
    val duplicate = openAt(fd, ".", directoryFlags)
    if (duplicate < 0) throw posixError("Cannot open directory for listing")
    val stream = fdopendir(duplicate) ?: run {
        val error = posixError("Cannot list feed directory")
        close(duplicate)
        throw error
    }
    try {
        while (true) {
            set_posix_errno(0)
            val entry = readdir(stream)
            if (entry == null) {
                if (errno != 0) throw posixError("Cannot list feed directory")
                break
            }
            val id = entry.pointed.d_name.toKString()
            if (isVisibleArticleId(id)) stampAt(fd, id)?.let { result[ArticleLocation(status, id)] = it }
        }
    } finally {
        closedir(stream)
    }
}

private fun readArticle(directory: Int, id: String): ArticleFile? = memScoped {
    // Check before opening to ignore special files, then check the actual opened inode.
    if (stampAt(directory, id) == null) return null
    val fd = openAt(directory, id, O_RDONLY or O_NOFOLLOW or O_CLOEXEC or O_NONBLOCK)
    if (fd < 0) {
        val code = errno
        if (code == ENOENT || code == ELOOP) return null
        throw posixError("Cannot open article '$id'", code)
    }
    try {
        val stat = alloc<stat>()
        if (fstat(fd, stat.ptr) != 0) throw posixError("Cannot inspect opened article '$id'")
        if (!stat.isRegular()) return null
        val buffer = Buffer()
        val chunk = ByteArray(16 * 1024)
        chunk.usePinned { pinned ->
            while (true) {
                val count = read(fd, pinned.addressOf(0), chunk.size.convert())
                when {
                    count > 0 -> buffer.write(chunk, endIndex = count.toInt())
                    count == 0L -> break
                    errno != EINTR -> throw posixError("Cannot read article '$id'")
                }
            }
        }
        ArticleFile(stat.fileStamp(), buffer.readString())
    } finally {
        close(fd)
    }
}

internal fun stat.isRegular() = st_mode.toInt() and S_IFMT == S_IFREG
private fun move(from: Int, to: Int, id: String, target: FeedStatus): Boolean {
    // No check-then-overwrite fallback: the kernel decides destination existence atomically.
    if (renameWithoutReplacing(from, to, id) != 0) {
        val code = errno
        if (code == EEXIST || code == ENOTEMPTY) throw ArchiveConflictException(id, target)
        throw posixError("Cannot move '$id' to $target", code)
    }
    return true
}

internal fun posixError(message: String, code: Int = errno) =
    IOException("$message: ${strerror(code)?.toKString()} (errno $code)")

internal actual fun atomicWriteState(path: Path, bytes: ByteArray) = memScoped {
    val template = "$path.tmp-XXXXXX".cstr.getPointer(this)
    val fd = mkstemp(template)
    if (fd < 0) throw posixError("Cannot create temporary state file")
    val temporary = template.toKString()
    var open = true
    var replaced = false
    try {
        bytes.usePinned { pinned ->
            var offset = 0
            while (offset < bytes.size) {
                val count = write(fd, pinned.addressOf(offset), (bytes.size - offset).convert())
                if (count <= 0 && (count == 0L || errno != EINTR)) throw posixError("Cannot write state")
                if (count > 0) offset += count.toInt()
            }
        }
        if (fsync(fd) != 0) throw posixError("Cannot flush state")
        open = false
        if (close(fd) != 0) throw posixError("Cannot close state")
        if (rename(temporary, path.toString()) != 0) throw posixError("Cannot replace state '$path'")
        replaced = true
    } finally {
        if (open) close(fd)
        if (!replaced) unlink(temporary)
    }
}

internal expect fun stat.fileStamp(): FileStamp
internal expect fun openAt(directory: Int, name: String, flags: Int): Int
internal expect fun makeDirectoryAt(directory: Int, name: String): Int
internal expect fun stampAt(directory: Int, id: String): FileStamp?
internal expect fun renameWithoutReplacing(from: Int, to: Int, id: String): Int
internal fun homeDirectory(): String = getenv("HOME")?.toKString()?.takeIf { it.startsWith('/') }
    ?: error("HOME is not an absolute directory; pass an explicit state path")
