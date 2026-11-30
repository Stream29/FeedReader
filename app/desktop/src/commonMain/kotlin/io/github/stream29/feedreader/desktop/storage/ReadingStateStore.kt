package io.github.stream29.feedreader.desktop.storage

import io.github.stream29.feedreader.shared.AppPreferences
import io.github.stream29.feedreader.shared.FeedInputValidation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.FileNotFoundException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Single-writer state for the host; store one instance per state path. */
class ReadingStateStore(private val path: Path = defaultStatePath()) {
    constructor(path: String) : this(Path(path))

    @Serializable
    private data class State(
        val readingProgress: Map<String, Double> = emptyMap(),
        val preferences: AppPreferences = AppPreferences(),
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private var state: State? = null

    suspend fun getReadingProgress(id: String): Double {
        requireVisibleArticleId(id)
        return progressById()[id] ?: 0.0
    }

    internal suspend fun progressById(): Map<String, Double> =
        withContext(Dispatchers.IO) { mutex.withLock { load().readingProgress } }

    suspend fun updateReadingProgress(id: String, scrollRatio: Double) {
        requireVisibleArticleId(id)
        val progress = FeedInputValidation.normalizeScrollRatio(scrollRatio)
        update { it.copy(readingProgress = it.readingProgress + (id to progress)) }
    }

    suspend fun getPreferences(): AppPreferences =
        withContext(Dispatchers.IO) { mutex.withLock { load().preferences } }

    suspend fun savePreferences(preferences: AppPreferences): AppPreferences {
        val normalized = FeedInputValidation.normalizePreferences(preferences)
        update { it.copy(preferences = normalized) }
        return normalized
    }

    private fun load(): State {
        state?.let { return it }
        val loaded = try {
            val text = SystemFileSystem.source(path).buffered().use { it.readString() }
            json.decodeFromString<State>(text)
        } catch (missing: FileNotFoundException) {
            // Some platforms also use FileNotFoundException for an inaccessible existing file.
            if (SystemFileSystem.exists(path)) throw missing
            State()
        }
        return loaded.copy(
            readingProgress = loaded.readingProgress.filterValues(Double::isFinite)
                .mapValues { FeedInputValidation.normalizeScrollRatio(it.value) },
            preferences = FeedInputValidation.normalizePreferences(loaded.preferences),
        ).also { state = it }
    }

    private suspend fun update(transform: (State) -> State) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val previous = load()
            val next = transform(previous)
            if (next != previous) {
                path.parent?.let { SystemFileSystem.createDirectories(it) }
                atomicWriteState(path, json.encodeToString(next).encodeToByteArray())
                state = next
            }
        }
    }
}
