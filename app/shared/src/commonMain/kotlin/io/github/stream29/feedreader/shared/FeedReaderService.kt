package io.github.stream29.feedreader.shared

import kotlinx.coroutines.flow.Flow
import kotlinx.rpc.annotations.Rpc

@Rpc
interface FeedReaderService {
    suspend fun getFeedSnapshot(): FeedSnapshot
    suspend fun searchFeeds(query: FeedQuery): List<FeedItemSummary>
    suspend fun getArticle(id: String): FeedItemDetail
    suspend fun setArchived(id: String, archived: Boolean): FeedItemSummary
    suspend fun updateReadingProgress(id: String, scrollRatio: Double)
    suspend fun getPreferences(): AppPreferences
    suspend fun savePreferences(preferences: AppPreferences): AppPreferences
    suspend fun openExternalUrl(url: String)
    suspend fun refreshIndex(): FeedSnapshot
    fun observeChanges(): Flow<FeedChangeEvent>
}
