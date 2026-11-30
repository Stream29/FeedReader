package io.github.stream29.feedreader.desktop.host

import io.github.stream29.feedreader.desktop.storage.LocalFeedRepository
import io.github.stream29.feedreader.shared.AppPreferences
import io.github.stream29.feedreader.shared.FeedInputValidation.normalizeFontSizePx
import io.github.stream29.feedreader.shared.FeedInputValidation.normalizeScrollRatio
import io.github.stream29.feedreader.shared.FeedInputValidation.requireValidArticleId
import io.github.stream29.feedreader.shared.FeedInputValidation.requireValidExternalUrl
import io.github.stream29.feedreader.shared.FeedQuery
import io.github.stream29.feedreader.shared.FeedReaderService

/** The repository coordinates the state store, index, and change stream under the same revision. */
class FeedReaderServiceImpl(
    private val repository: LocalFeedRepository,
    private val externalUrlLauncher: ExternalUrlLauncher = ExternalUrlLauncher(),
) : FeedReaderService {
    override suspend fun getFeedSnapshot() = repository.getFeedSnapshot()
    override suspend fun searchFeeds(query: FeedQuery) = repository.searchFeeds(query)
    override suspend fun getArticle(id: String) = repository.getArticle(requireValidArticleId(id))
    override suspend fun setArchived(id: String, archived: Boolean) =
        repository.setArchived(requireValidArticleId(id), archived)

    override suspend fun updateReadingProgress(id: String, scrollRatio: Double) =
        repository.updateReadingProgress(requireValidArticleId(id), normalizeScrollRatio(scrollRatio))

    override suspend fun getPreferences() = repository.getPreferences()
    override suspend fun savePreferences(preferences: AppPreferences) =
        repository.savePreferences(preferences.copy(fontSizePx = normalizeFontSizePx(preferences.fontSizePx)))

    override suspend fun openExternalUrl(url: String) = externalUrlLauncher.open(requireValidExternalUrl(url))
    override suspend fun refreshIndex() = repository.refreshIndex()

    // The directory monitor refreshes this same repository; its events also arrive here.
    override fun observeChanges() = repository.observeChanges()
}
