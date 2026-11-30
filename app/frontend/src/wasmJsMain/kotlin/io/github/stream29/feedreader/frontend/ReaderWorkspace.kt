package io.github.stream29.feedreader.frontend

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.feedreader.shared.FeedItemSummary
import io.github.stream29.feedreader.shared.RightToolWindow

@Composable
internal fun ReaderWorkspace(
    ui: FeedReaderUiState,
    bridge: DomReaderBridge,
    covered: Boolean,
    modifier: Modifier,
) {
    Box(modifier.background(MaterialTheme.colorScheme.background)) {
        // Keep the same frame across tool window changes, loading and article switches.
        DomMarkdownReader(ui, bridge, covered, Modifier.matchParentSize())
        when {
            ui.articleLoading ->
                PaneMessage("正在打开文章", "正在读取 Markdown 正文。", loading = true)
            ui.selectedItem == null -> PaneMessage("阅读区", "从文章列表中选择一篇文章。")
            ui.selectedDetail == null -> PaneMessage("无法显示正文", "请再次选择文章，或刷新索引。")
            !bridge.isReady -> PaneMessage("正在启动阅读器", "正在载入离线排版资源。", loading = true)
        }
    }
}

@Composable
internal fun RightPane(
    ui: FeedReaderUiState,
    viewModel: FeedReaderViewModel,
    onJump: (String) -> Unit,
    modifier: Modifier,
) {
    val structure = ui.rightToolWindow == RightToolWindow.STRUCTURE
    ToolWindowPane(
        if (structure) "目录" else "文章信息", "收起右栏", viewModel::collapseRightSidebar, modifier,
    ) {
        if (structure) {
            ReaderToc(ui, onJump)
        } else {
            val item = ui.selectedItem
            if (item == null) PaneMessage("未选择文章")
            else ReaderDetails(item, ui.tag, viewModel)
        }
    }
}

@Composable
private fun ReaderToc(ui: FeedReaderUiState, onJump: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val headings = ui.headings.filter { it.level in 1..4 }
    val firstLevel = headings.minOfOrNull { it.level }
    if (firstLevel == null) {
        PaneMessage(if (ui.articleLoading) "正在载入目录" else "没有可跳转的章节")
        return
    }
    LazyColumn(contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)) {
        items(headings, key = { it.id }) { heading ->
            val indent = ((heading.level - firstLevel) * 10).dp
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).clickable(role = Role.Button) { onJump(heading.id) }
                    .padding(start = 6.dp + indent, end = 6.dp, top = 4.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OneLine("H${heading.level}", color = colors.onSurfaceVariant)
                Text(
                    heading.text.ifBlank { "未命名小节" }, Modifier.weight(1f),
                    color = colors.onSurface, style = MaterialTheme.typography.bodySmall,
                    fontWeight = if (heading.level == firstLevel) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ReaderDetails(item: FeedItemSummary, selectedTag: String?, viewModel: FeedReaderViewModel) {
    val colors = MaterialTheme.colorScheme
    LazyColumn(
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item {
            Text(
                item.title, Modifier.semantics { heading() }, color = colors.onSurface,
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
            )
        }
        item { HorizontalDivider(color = colors.outlineVariant) }
        item { DetailField("作者", item.author) }
        item { DetailField("发布日期", item.date) }
        item { DetailField("分类", item.category) }
        item {
            SectionLabel("标签")
            if (item.tags.isEmpty()) Text("—", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            else FlowRow(
                Modifier.fillMaxWidth().padding(top = 3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                item.tags.forEach { tag ->
                    val active = tag.equals(selectedTag, ignoreCase = true)
                    Box(Modifier.clip(RoundedCornerShape(4.dp)).background(colors.surfaceContainerHighest)) {
                        CompactAction("#$tag", active = active) { viewModel.selectTag(tag.takeUnless { active }) }
                    }
                }
            }
        }
        item { HorizontalDivider(color = colors.outlineVariant) }
        item { DetailField("字数", "${item.wordCount}") }
        item { DetailField("预计耗时", "${item.estimatedMinutes} 分钟") }
        item { DetailField("阅读进度", item.readingProgress.percentLabel()) }
        item { DetailField("文件名", item.id) }
        if (item.sourceUrl != null) {
            item {
                CompactAction("打开原视频/原文", primary = true,
                    onClick = viewModel::openSelectedSourceUrl)
            }
        }
    }
}

@Composable
private fun DetailField(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        SectionLabel(label)
        Text(value.ifBlank { "—" }, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodySmall)
    }
}
