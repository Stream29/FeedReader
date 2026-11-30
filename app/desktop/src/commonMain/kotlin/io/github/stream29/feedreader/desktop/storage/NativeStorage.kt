package io.github.stream29.feedreader.desktop.storage

import io.github.stream29.feedreader.shared.FeedInputValidation
import io.github.stream29.feedreader.shared.FeedStatus
import kotlinx.io.IOException
import kotlinx.io.files.Path

internal data class ArticleLocation(val status: FeedStatus, val id: String)
internal data class FileStamp(val size: Long, val modifiedNanos: Long) {
    val modifiedEpochMs: Long get() = modifiedNanos / 1_000_000
}
internal data class ArticleFile(val stamp: FileStamp, val markdown: String)

/** Implementations resolve a trusted root and never follow links in either feed partition. */
internal expect class NativeFeedDirectory(path: String) {
    val name: String
    fun scan(): Map<ArticleLocation, FileStamp>
    fun read(location: ArticleLocation): ArticleFile?
    fun setArchived(id: String, archived: Boolean): Boolean
}

internal expect fun defaultStatePath(): Path
internal expect fun atomicWriteState(path: Path, bytes: ByteArray)

internal fun requireVisibleArticleId(id: String): String =
    FeedInputValidation.requireValidArticleId(id).also {
        require(!it.startsWith('.')) { "Hidden files are not feed articles" }
    }

internal fun isVisibleArticleId(id: String): Boolean = runCatching { requireVisibleArticleId(id) }.isSuccess

class ArchiveConflictException(val articleId: String, val targetStatus: FeedStatus) :
    IOException("Cannot move '$articleId' to $targetStatus: a destination with that name already exists")

internal const val archiveDirectoryName = "archived"
internal fun missingArticle(id: String) = NoSuchElementException("No accessible Markdown article named '$id'")
