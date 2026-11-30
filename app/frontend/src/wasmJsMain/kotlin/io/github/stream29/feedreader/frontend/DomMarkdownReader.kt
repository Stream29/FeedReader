@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.feedreader.frontend

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.HtmlElementView
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.serialization.SerializationException
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLIFrameElement
import org.w3c.dom.MessageEvent
import org.w3c.dom.events.Event
import kotlin.js.js

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DomMarkdownReader(
    ui: FeedReaderUiState,
    bridge: DomReaderBridge,
    covered: Boolean,
    modifier: Modifier,
) {
    HtmlElementView(
        factory = bridge::mount,
        modifier = modifier,
        update = { frame ->
            val detail = ui.selectedDetail
            val item = ui.selectedItem
            val article = detail?.takeIf { it.summary.id == item?.id }?.let {
                ReaderCommand.SetArticle(
                    id = it.summary.id,
                    markdown = it.markdownBody,
                    initialScrollRatio = (item?.readingProgress ?: it.summary.readingProgress)
                        .takeIf(Double::isFinite)?.coerceIn(0.0, 1.0) ?: 0.0,
                )
            }
            bridge.update(
                frame,
                article,
                ReaderCommand.SetStyle(ui.preferences.theme.name.lowercase(), ui.preferences.fontSizePx),
                ui.isReaderOccluded,
                covered,
            )
        },
        onRelease = bridge::unmount,
    )
}

internal class DomReaderBridge(private val viewModel: FeedReaderViewModel) {
    private val origin = window.location.origin
    private var frame: HTMLIFrameElement? = null
    private var hasArticle = false
    private var occluded = false
    private var covered = false
    var isReady by mutableStateOf(false)
        private set

    private var sync = newSync()
    private val onMessage: (Event) -> Unit = { if (it is MessageEvent) receive(it) }
    fun mount(): HTMLIFrameElement {
        val element = (document.createElement("iframe") as HTMLIFrameElement).apply {
            title = "文章正文"
            style.cssText = "display:block;width:100%;height:100%;border:0;visibility:hidden;pointer-events:none;"
            setAttribute("aria-hidden", "true")
            tabIndex = -1
        }
        frame = element
        window.addEventListener("message", onMessage)
        // Install the listener before starting navigation, including for cached assets.
        element.src = "/reader/reader.html"
        return element
    }

    fun update(
        element: HTMLIFrameElement,
        article: ReaderCommand.SetArticle?,
        style: ReaderCommand.SetStyle,
        occluded: Boolean,
        covered: Boolean,
    ) {
        hasArticle = article != null
        this.occluded = occluded
        this.covered = covered
        sync.update(article, style, covered)
        updateInteraction(element)
    }

    fun scrollToHeading(headingId: String) {
        if (!occluded) sync.scrollToHeading(headingId)
    }

    fun unmount(element: HTMLIFrameElement) {
        if (frame != element) return
        window.removeEventListener("message", onMessage)
        frame = null
        isReady = false
        hasArticle = false
        occluded = false
        covered = false
        sync = newSync()
    }

    private fun newSync() = ReaderMessageSync { command ->
        frame?.let { postReaderMessage(it, origin, readerMessageJson.encodeToString(ReaderCommand.serializer(), command)) }
    }

    private fun receive(event: MessageEvent) {
        val element = frame ?: return
        if (origin == "null" || event.origin != origin || !isReaderSource(event, element)) return
        val payload = readerMessagePayload(event) ?: return
        val message = try {
            readerMessageJson.decodeFromString(ReaderEvent.serializer(), payload)
        } catch (_: SerializationException) {
            return
        }
        when (message) {
            ReaderEvent.Ready -> {
                isReady = true
                sync.onReady()
                updateInteraction(element)
            }
            is ReaderEvent.Headings -> if (sync.acceptsArticleEvent(message.id)) {
                viewModel.onReaderHeadings(message.id, message.headings)
            }
            is ReaderEvent.ScrollProgress -> if (sync.acceptsArticleEvent(message.id)) {
                viewModel.onReaderScrollProgress(message.id, message.ratio)
            }
            is ReaderEvent.OpenExternalUrl -> if (isReady && hasArticle && !occluded) {
                viewModel.openExternalUrl(message.url)
            }
        }
    }

    private fun updateInteraction(element: HTMLIFrameElement) {
        // A splitter drag blocks pointer/focus without hiding the live article.
        val visible = isReady && hasArticle && !covered
        val interactive = visible && !occluded
        // Interop's placement wrapper also sits above the Compose canvas.
        (element.parentElement as? HTMLElement)?.style?.setProperty("pointer-events", "none")
        element.style.setProperty("pointer-events", if (interactive) "auto" else "none")
        element.style.visibility = if (visible) "visible" else "hidden"
        element.tabIndex = if (interactive) 0 else -1
        element.setAttribute("aria-hidden", (!interactive).toString())
        if (!interactive) element.blur()
    }
}

private fun isReaderSource(event: MessageEvent, frame: HTMLIFrameElement): Boolean =
    js("frame.contentWindow !== null && event.source === frame.contentWindow")

private fun readerMessagePayload(event: MessageEvent): String? = js("""{
    const data = event.data;
    if (!data || typeof data !== "object" || typeof data.type !== "string") return null;
    try { return JSON.stringify(data) ?? null; } catch { return null; }
}""")

// Calling the iframe's own method from a Wasm callback makes WebKit attribute
// the message to the iframe. Use the parent's method with the iframe as target
// so the receiver can still require both the parent source and matching origin.
private fun postReaderMessage(frame: HTMLIFrameElement, origin: String, payload: String): Unit = js("""{
    const target = frame.contentWindow;
    if (target !== null) window.postMessage.call(target, JSON.parse(payload), origin);
}""")
