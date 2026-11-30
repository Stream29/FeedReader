@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.feedreader.frontend

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.feedreader.shared.FeedInputValidation
import io.github.stream29.feedreader.shared.FeedSortOrder
import io.github.stream29.feedreader.shared.FeedStatus
import io.github.stream29.feedreader.shared.LeftToolWindow
import io.github.stream29.feedreader.shared.ReaderTheme
import io.github.stream29.feedreader.shared.RightToolWindow
import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import kotlin.js.js

@Composable
internal fun FeedReaderApp(viewModel: FeedReaderViewModel) {
    val ui by viewModel.state.collectAsState()
    FeedReaderTheme(ui.preferences.theme) {
        val bridge = remember(viewModel) { DomReaderBridge(viewModel) }
        var sortOpen by remember { mutableStateOf(false) }
        var isFullscreen by remember { mutableStateOf(documentIsFullscreen()) }
        DisposableEffect(Unit) {
            val onFullscreenChange: (Event) -> Unit = { isFullscreen = documentIsFullscreen() }
            document.addEventListener("fullscreenchange", onFullscreenChange)
            isFullscreen = documentIsFullscreen()
            onDispose {
                document.removeEventListener("fullscreenchange", onFullscreenChange)
            }
        }

        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                MainHeader(ui, viewModel, isFullscreen)
                WorkbenchBody(
                    ui, viewModel, bridge, { sortOpen = true }, sortOpen,
                    Modifier.weight(1f).fillMaxWidth(),
                )
                StatusBar(ui, viewModel)
            }
            if (sortOpen) {
                DisposableEffect(viewModel) {
                    viewModel.onOverlayOpened()
                    val onKeyDown: (Event) -> Unit = { event ->
                        if (event is KeyboardEvent && event.key == "Escape" && !event.isComposing) {
                            sortOpen = false
                            event.preventDefault()
                            event.stopPropagation()
                        }
                    }
                    window.addEventListener("keydown", onKeyDown, true)
                    onDispose {
                        window.removeEventListener("keydown", onKeyDown, true)
                        viewModel.onOverlayClosed()
                    }
                }
                SortOverlay(ui.sortOrder, onDismiss = { sortOpen = false }) {
                    viewModel.selectSortOrder(it)
                    sortOpen = false
                }
            }
        }
    }
}

@Composable
private fun WorkbenchBody(
    ui: FeedReaderUiState,
    viewModel: FeedReaderViewModel,
    bridge: DomReaderBridge,
    onOpenSort: () -> Unit,
    sortOpen: Boolean,
    modifier: Modifier,
) {
    val connected = ui.connectionState == FeedConnectionState.Connected
    BoxWithConstraints(modifier) {
        val widths = workbenchWidths(maxWidth, ui.preferences)
        Row(Modifier.fillMaxSize()) {
            ToolWindowStripe(StripeSide.LEFT) {
                StripeAction(ToolIcon.ARTICLES, ui.leftToolWindow == LeftToolWindow.ARTICLES, connected) {
                    viewModel.toggleLeftToolWindow(LeftToolWindow.ARTICLES)
                }
                StripeAction(ToolIcon.FILTERS, ui.leftToolWindow == LeftToolWindow.FILTERS, connected, ui.hasFacetFilter) {
                    viewModel.toggleLeftToolWindow(LeftToolWindow.FILTERS)
                }
            }
            if (ui.leftToolWindow != null) {
                LeftPane(
                    ui, viewModel, onOpenSort,
                    Modifier.paneWidth(widths.left),
                )
                VerticalSplitter(widths.left, widths.leftRange, StripeSide.LEFT, connected, viewModel)
            }
            ReaderWorkspace(ui, bridge, covered = sortOpen, modifier = Modifier.weight(1f).fillMaxHeight())
            if (ui.rightToolWindow != null) {
                VerticalSplitter(widths.right, widths.rightRange, StripeSide.RIGHT, connected, viewModel)
                RightPane(ui, viewModel, bridge::scrollToHeading, Modifier.paneWidth(widths.right))
            }
            ToolWindowStripe(StripeSide.RIGHT) {
                StripeAction(ToolIcon.STRUCTURE, ui.rightToolWindow == RightToolWindow.STRUCTURE, connected) {
                    viewModel.toggleRightToolWindow(RightToolWindow.STRUCTURE)
                }
                StripeAction(ToolIcon.DETAILS, ui.rightToolWindow == RightToolWindow.DETAILS, connected) {
                    viewModel.toggleRightToolWindow(RightToolWindow.DETAILS)
                }
            }
        }
    }
}

/** Render in the same scene instead of layering a second canvas over the DOM reader. */
@Composable
private fun SortOverlay(sort: FeedSortOrder, onDismiss: () -> Unit, onSelect: (FeedSortOrder) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(6.dp)
    val currentOption = remember { FocusRequester() }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(
            Modifier.matchParentSize().background(colors.scrim.copy(alpha = .32f))
                .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        )
        Column(
            Modifier.padding(16.dp).widthIn(max = 260.dp).fillMaxWidth().clip(shape)
                .background(colors.surface).border(1.dp, colors.outlineVariant, shape)
                .semantics { paneTitle = "文章排序" }.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            SectionLabel("文章排序")
            for (option in FeedSortOrder.entries) {
                val active = option == sort
                CompactAction(
                    option.label, Modifier.fillMaxWidth().then(if (active) Modifier.focusRequester(currentOption) else Modifier),
                    active = active,
                ) { onSelect(option) }
            }
            CompactAction("取消", Modifier.align(Alignment.End), onClick = onDismiss)
        }
    }
    LaunchedEffect(Unit) { currentOption.requestFocus() }
}

@Composable
private fun MainHeader(ui: FeedReaderUiState, viewModel: FeedReaderViewModel, isFullscreen: Boolean) {
    val colors = MaterialTheme.colorScheme
    val item = ui.selectedItem
    val prefs = ui.preferences
    val connected = ui.connectionState == FeedConnectionState.Connected
    val index = ui.visibleItems.indexOfFirst { it.id == ui.selectedId }
    Column(Modifier.fillMaxWidth().height(36.dp).background(colors.surfaceContainer)) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp)) {
            val toolbarLimit = (maxWidth - 78.dp).coerceAtLeast(0.dp)
            Row(Modifier.fillMaxSize(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                Text(
                    "MyFeed",
                    Modifier.clip(RoundedCornerShape(4.dp)).background(colors.primaryContainer)
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                    color = colors.onPrimaryContainer, style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold, maxLines = 1,
                )
                Text("›", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                Text(
                    item?.title ?: ui.category ?: ui.status.label, Modifier.weight(1f),
                    color = colors.onSurface, style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Row(
                    Modifier.widthIn(max = toolbarLimit).horizontalScroll(rememberScrollState()),
                    Arrangement.spacedBy(3.dp), Alignment.CenterVertically,
                ) {
                    CompactAction("‹", hint = "上一篇", enabled = index > 0, onClick = viewModel::selectPreviousArticle)
                    CompactAction("›", hint = "下一篇", enabled = index in 0 until ui.visibleItems.lastIndex,
                        onClick = viewModel::selectNextArticle)
                    CompactAction(
                        if (item?.status == FeedStatus.ARCHIVED) "取消归档" else "归档",
                        enabled = connected && item != null, primary = true, onClick = viewModel::toggleArchiveSelected,
                    )
                    if (item?.sourceUrl != null) {
                        CompactAction("原视频", enabled = connected, onClick = viewModel::openSelectedSourceUrl)
                    }
                    CompactAction("A-", hint = "缩小字号",
                        enabled = connected && prefs.fontSizePx > FeedInputValidation.normalizeFontSizePx(0)) {
                        viewModel.updatePreferences { it.copy(fontSizePx = it.fontSizePx - 1) }
                    }
                    CompactAction("A+", hint = "放大字号",
                        enabled = connected && prefs.fontSizePx < FeedInputValidation.normalizeFontSizePx(Int.MAX_VALUE)) {
                        viewModel.updatePreferences { it.copy(fontSizePx = it.fontSizePx + 1) }
                    }
                    CompactAction(prefs.theme.label, enabled = connected) {
                        viewModel.updatePreferences { it.copy(theme = it.theme.next) }
                    }
                    CompactAction("专注", enabled = connected, active = ui.isZenMode, onClick = viewModel::toggleZenMode)
                    CompactAction(
                        if (isFullscreen) "退出全屏" else "全屏",
                        enabled = fullscreenSupported(), active = isFullscreen, onClick = ::toggleDocumentFullscreen,
                    )
                }
            }
        }
        HorizontalDivider(color = colors.outlineVariant)
    }
}

private fun documentIsFullscreen(): Boolean = js("document.fullscreenElement != null")

private fun fullscreenSupported(): Boolean = js("""document.fullscreenEnabled === true &&
    typeof document.documentElement?.requestFullscreen === "function" &&
    typeof document.exitFullscreen === "function" """)

// Call directly from the button click so the browser still sees user activation.
private fun toggleDocumentFullscreen(): Unit = js("""{
    try {
        const pending = document.fullscreenElement
            ? document.exitFullscreen?.() : document.documentElement?.requestFullscreen?.();
        pending?.catch(() => {});
    } catch (_) {
        // Some embedded browsers expose the API but deny fullscreen.
    }
}""")

@Composable
private fun StatusBar(ui: FeedReaderUiState, viewModel: FeedReaderViewModel) {
    val colors = MaterialTheme.colorScheme
    val connected = ui.connectionState == FeedConnectionState.Connected
    val error = ui.errorMessage
    val filterSummary = listOfNotNull(
        ui.category, ui.tag?.let { "#$it" }, ui.author, ui.searchKeyword.takeIf { it.isNotBlank() },
    ).joinToString(" · ")
    Column(Modifier.fillMaxWidth().height(24.dp).background(colors.surfaceContainer)) {
        HorizontalDivider(color = colors.outlineVariant)
        Row(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f), Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
            ) {
                StatusDot(connected)
                StatusText(if (connected) "已连接" else "重连中")
                StatusText("${ui.status.label} ${ui.visibleItems.size} 篇")
                if (error != null) {
                    OneLine(error, Modifier.weight(1f), color = colors.error)
                    CompactAction("×", hint = "关闭提示", onClick = viewModel::dismissError)
                } else if (filterSummary.isNotEmpty()) {
                    StatusText(filterSummary, Modifier.weight(1f, fill = false))
                }
            }
            StatusText(ui.selectedItem?.let { "进度 ${it.readingProgress.percentLabel()}" } ?: "进度 —")
            StatusText("${ui.preferences.fontSizePx}px")
        }
    }
}

@Composable
private fun StatusText(text: String, modifier: Modifier = Modifier) =
    OneLine(text, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant)

private val ReaderTheme.label get() = when (this) {
    ReaderTheme.SYSTEM -> "系统"
    ReaderTheme.LIGHT -> "浅色"
    ReaderTheme.DARK -> "深色"
}

private val ReaderTheme.next get() = when (this) {
    ReaderTheme.SYSTEM -> ReaderTheme.LIGHT
    ReaderTheme.LIGHT -> ReaderTheme.DARK
    ReaderTheme.DARK -> ReaderTheme.SYSTEM
}
