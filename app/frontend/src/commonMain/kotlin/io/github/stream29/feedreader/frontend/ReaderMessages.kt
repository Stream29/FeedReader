package io.github.stream29.feedreader.frontend

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal val readerMessageJson = Json {
    classDiscriminator = "type"
    ignoreUnknownKeys = true
}

@Serializable
internal sealed interface ReaderCommand {
    @Serializable
    @SerialName("setArticle")
    data class SetArticle(val id: String, val markdown: String, val initialScrollRatio: Double) : ReaderCommand

    @Serializable
    @SerialName("setStyle")
    data class SetStyle(val theme: String, val fontSize: Int) : ReaderCommand

    @Serializable
    @SerialName("setOccluded")
    data class SetOccluded(val occluded: Boolean) : ReaderCommand

    @Serializable
    @SerialName("scrollToHeading")
    data class ScrollToHeading(val headingId: String) : ReaderCommand
}

@Serializable
internal sealed interface ReaderEvent {
    @Serializable
    @SerialName("ready")
    data object Ready : ReaderEvent

    @Serializable
    @SerialName("headings")
    data class Headings(val id: String, val headings: List<TocHeading>) : ReaderEvent

    @Serializable
    @SerialName("scrollProgress")
    data class ScrollProgress(val id: String, val ratio: Double) : ReaderEvent

    @Serializable
    @SerialName("openExternalUrl")
    data class OpenExternalUrl(val url: String) : ReaderEvent
}

/** Cache the latest projection until the document has installed its message listener. */
internal class ReaderMessageSync(private val send: (ReaderCommand) -> Unit) {
    private var ready = false
    private var article: ReaderCommand.SetArticle? = null
    private var style: ReaderCommand.SetStyle? = null
    private var occlusion = ReaderCommand.SetOccluded(false)
    private var sentArticle: ReaderCommand.SetArticle? = null
    private var sentStyle: ReaderCommand.SetStyle? = null
    private var sentOcclusion: ReaderCommand.SetOccluded? = null

    fun update(article: ReaderCommand.SetArticle?, style: ReaderCommand.SetStyle, occluded: Boolean) {
        this.article = article
        this.style = style
        occlusion = ReaderCommand.SetOccluded(occluded)
        flush()
    }

    fun onReady() {
        ready = true
        sentArticle = null
        sentStyle = null
        sentOcclusion = null
        flush()
    }

    fun acceptsArticleEvent(id: String): Boolean = ready && article?.id == id && sentArticle?.id == id

    fun scrollToHeading(headingId: String) {
        if (ready && article != null && !occlusion.occluded) send(ReaderCommand.ScrollToHeading(headingId))
    }

    private fun flush() {
        if (!ready) return
        style?.let {
            if (sentStyle != it) send(it)
            sentStyle = it
        }
        article.let {
            // A progress event only changes the next restore point; it must not rerender the document.
            if (it != null && (sentArticle?.id != it.id || sentArticle?.markdown != it.markdown)) send(it)
            sentArticle = it
        }
        if (sentOcclusion != occlusion) send(occlusion)
        sentOcclusion = occlusion
    }
}
