package io.github.stream29.feedreader.frontend

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.feedreader.shared.FeedFacetCount
import io.github.stream29.feedreader.shared.FeedItemSummary
import io.github.stream29.feedreader.shared.FeedSortOrder
import io.github.stream29.feedreader.shared.FeedStatus
import io.github.stream29.feedreader.shared.LeftToolWindow

@Composable
internal fun LeftPane(
    ui: FeedReaderUiState,
    viewModel: FeedReaderViewModel,
    onOpenSort: () -> Unit,
    modifier: Modifier,
) {
    val articles = ui.leftToolWindow == LeftToolWindow.ARTICLES
    ToolWindowPane(
        if (articles) "文章 · ${ui.status.label} ${ui.visibleItems.size}" else "订阅筛选",
        "收起左栏", viewModel::collapseLeftSidebar, modifier,
        tools = {
            if (articles) {
                val enabled = !ui.isRefreshing && ui.connectionState == FeedConnectionState.Connected
                CompactAction(if (ui.isRefreshing) "刷新中" else "刷新", enabled = enabled, onClick = viewModel::refresh)
            }
        },
    ) {
        if (articles) {
            ArticleList(ui, viewModel, onOpenSort)
        } else {
            FeedFilters(ui, viewModel)
        }
    }
}

@Composable
private fun FeedFilters(ui: FeedReaderUiState, viewModel: FeedReaderViewModel) {
    val colors = MaterialTheme.colorScheme
    val categories = remember(ui.facets.categories, ui.category) {
        categoryTree(withSelectedFacet(ui.facets.categories, ui.category))
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        StatusSegments(ui, viewModel, Modifier.weight(1f))
        CompactAction("清除", hint = "清除筛选", enabled = ui.hasFacetFilter || ui.searchKeyword.isNotEmpty(),
            onClick = viewModel::clearFilters)
    }
    HorizontalDivider(color = colors.outlineVariant)
    LazyColumn(contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)) {
        facetHeading("分类", categories.isEmpty())
        items(categories, key = { "category:${it.path}" }) { category ->
            FacetRow(
                category.label, category.count, category.value != null && category.value.equals(ui.category, true),
                indent = category.depth,
                onClick = category.value?.let { value ->
                    { viewModel.selectCategory(value.takeUnless { it.equals(ui.category, true) }) }
                },
            )
        }
        facetSection("热门标签", ui.facets.tags.take(12), ui.tag, viewModel::selectTag)
        facetSection("作者", ui.facets.authors, ui.author, viewModel::selectAuthor)
    }
}

internal val FeedReaderUiState.hasFacetFilter get() = category != null || tag != null || author != null

private fun withSelectedFacet(facets: List<FeedFacetCount>, selected: String?): List<FeedFacetCount> =
    if (selected != null && facets.none { it.name.equals(selected, ignoreCase = true) }) {
        listOf(FeedFacetCount(selected, 0)) + facets
    } else facets

private data class CategoryNode(
    val children: MutableMap<String, CategoryNode> = linkedMapOf(),
    var facet: FeedFacetCount? = null,
    var count: Int = 0,
)

private data class CategoryRow(val path: String, val label: String, val value: String?, val count: Int, val depth: Int)

/** Slash-separated categories form a tree; only actual category values can be selected. */
private fun categoryTree(facets: List<FeedFacetCount>): List<CategoryRow> {
    val root = CategoryNode()
    for (facet in facets) {
        var node = root
        for (part in facet.name.split(" / ")) {
            node = node.children.getOrPut(part) { CategoryNode() }
            node.count += facet.count
        }
        node.facet = facet
    }
    return buildList {
        fun visit(node: CategoryNode, prefix: String, depth: Int) {
            for ((label, child) in node.children) {
                val path = if (depth == 0) label else "$prefix / $label"
                val facet = child.facet
                add(CategoryRow(path, label, facet?.name, facet?.count ?: child.count, depth))
                visit(child, path, depth + 1)
            }
        }
        visit(root, "", 0)
    }
}

private fun LazyListScope.facetSection(
    title: String,
    facets: List<FeedFacetCount>,
    selected: String?,
    select: (String?) -> Unit,
) {
    val options = withSelectedFacet(facets, selected)
    facetHeading(title, options.isEmpty())
    items(options, key = { "$title:${it.name}" }) { facet ->
        val active = facet.name.equals(selected, ignoreCase = true)
        FacetRow(facet.name, facet.count, active) { select(facet.name.takeUnless { active }) }
    }
}

private fun LazyListScope.facetHeading(title: String, empty: Boolean) {
    item(key = title) { SectionLabel(title, Modifier.padding(start = 4.dp, top = 8.dp, bottom = 3.dp)) }
    if (empty) {
        item {
            OneLine("暂无", Modifier.padding(start = 4.dp, bottom = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun FacetRow(label: String, count: Int, active: Boolean, indent: Int = 0, onClick: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 24.dp).clip(RoundedCornerShape(4.dp))
            .background(if (active) colors.primaryContainer else colors.surface)
            .then(if (onClick == null) Modifier else Modifier.selectable(active, role = Role.Button, onClick = onClick))
            .padding(start = 6.dp + (indent.coerceAtMost(5) * 10).dp, end = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OneLine(if (onClick == null) "▾ $label" else label, Modifier.weight(1f),
            color = if (active) colors.onPrimaryContainer else colors.onSurface, small = false)
        OneLine("$count", color = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant)
    }
}

@Composable
private fun ArticleList(
    ui: FeedReaderUiState,
    viewModel: FeedReaderViewModel,
    onOpenSort: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    val listState = rememberLazyListState()
    val selectedIndex = ui.visibleItems.indexOfFirst { it.id == ui.selectedId }
    LaunchedEffect(ui.status, ui.selectedId, selectedIndex) {
        if (selectedIndex >= 0 && listState.layoutInfo.visibleItemsInfo.none { it.index == selectedIndex }) {
            listState.scrollToItem(selectedIndex)
        }
    }
    val pending = ui.isLoading || ui.searchLoading || ui.isRefreshing
    Column {
        Column(Modifier.padding(horizontal = 6.dp, vertical = 5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SearchField(ui.searchKeyword, viewModel::updateSearchKeyword)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusSegments(ui, viewModel, Modifier.weight(1f))
                CompactAction("排序", hint = "排序：${ui.sortOrder.label}") {
                    focusManager.clearFocus()
                    onOpenSort()
                }
            }
            if (ui.hasFacetFilter) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    ui.category?.let { FilterChip(it, "分类", onClear = { viewModel.selectCategory(null) }) }
                    ui.tag?.let { FilterChip("#$it", "标签", onClear = { viewModel.selectTag(null) }) }
                    ui.author?.let { FilterChip(it, "作者", onClear = { viewModel.selectAuthor(null) }) }
                }
            }
        }
        if (pending) LinearProgressIndicator(Modifier.fillMaxWidth().height(1.dp))
        else HorizontalDivider(color = colors.outlineVariant)

        if (ui.visibleItems.isEmpty()) {
            when {
                ui.isLoading -> PaneMessage("正在载入订阅", "连接到本地索引后将显示文章。", loading = true)
                ui.searchLoading -> PaneMessage("正在搜索", "正在匹配标题和正文。", loading = true)
                ui.searchKeyword.isNotBlank() || ui.category != null || ui.tag != null || ui.author != null ->
                    PaneMessage("没有匹配的文章", "试试更短的关键词，或清除筛选。")
                ui.status == FeedStatus.UNREAD -> PaneMessage("未读已清空", "可以切换到已归档，继续阅读旧文章。")
                else -> PaneMessage("还没有归档文章", "归档后的文章会出现在这里。")
            }
        } else {
            LazyColumn(state = listState, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp)) {
                items(ui.visibleItems, key = { "${it.status}:${it.id}" }) { item ->
                    ArticleRow(item, selected = item.id == ui.selectedId) {
                        focusManager.clearFocus()
                        viewModel.selectArticle(item.id)
                    }
                    HorizontalDivider(Modifier.padding(horizontal = 4.dp), color = colors.outlineVariant)
                }
            }
        }
    }
}

@Composable
private fun FilterChip(label: String, kind: String, onClear: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.height(22.dp).clip(RoundedCornerShape(4.dp)).background(colors.primaryContainer)
            .semantics { contentDescription = "清除$kind：$label" }
            .clickable(role = Role.Button, onClick = onClear).padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OneLine(label, Modifier.weight(1f, fill = false), colors.onPrimaryContainer)
        OneLine("×", color = colors.onPrimaryContainer)
    }
}

@Composable
private fun StatusSegments(ui: FeedReaderUiState, viewModel: FeedReaderViewModel, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(4.dp)
    val focus = LocalFocusManager.current
    Row(modifier.clip(shape).background(colors.surfaceContainerLow).border(1.dp, colors.outlineVariant, shape)) {
        for ((status, count) in listOf(FeedStatus.UNREAD to ui.facets.unreadCount, FeedStatus.ARCHIVED to ui.facets.archivedCount)) {
            // Keep more room for the longer archived label.
            val weight = if (status == FeedStatus.ARCHIVED) 1.2f else 1f
            CompactAction("${status.label} $count", Modifier.weight(weight), active = ui.status == status) {
                focus.clearFocus()
                viewModel.selectStatus(status)
            }
        }
    }
}

@Composable
private fun SearchField(
    keyword: String,
    onChange: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(4.dp)
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    BasicTextField(
        value = keyword,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth().focusRequester(focus).onFocusChanged {
            focused = it.isFocused
        }.semantics { contentDescription = "搜索标题或正文" },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        decorationBox = { field ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 28.dp).clip(shape).background(colors.background)
                    .border(1.dp, if (focused) colors.primary else colors.outlineVariant, shape)
                    .padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    if (keyword.isEmpty()) {
                        Text("搜索标题或正文", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    field()
                }
                if (keyword.isNotEmpty()) {
                    CompactAction("×", hint = "清空搜索") { onChange(""); focus.requestFocus() }
                }
            }
        },
    )
}

internal val FeedSortOrder.label get() = when (this) {
    FeedSortOrder.DATE_DESC -> "最新优先"
    FeedSortOrder.DATE_ASC -> "最早优先"
    FeedSortOrder.TITLE_ASC -> "按标题"
}

@Composable
private fun ArticleRow(item: FeedItemSummary, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val muted = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant
    val progress = item.readingProgress.safeProgress()
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp))
            .background(if (selected) colors.primaryContainer else colors.surface)
            .selectable(selected = selected, role = Role.Button, onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 5.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            item.title, color = if (selected) colors.onPrimaryContainer else colors.onSurface,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        Row(
            Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OneLine(listOf(item.date, item.author).filter(String::isNotBlank).joinToString(" · "),
                Modifier.weight(1f), color = muted)
            if (item.hasMermaid) ArticleBadge("Mermaid")
            if (item.hasMath) ArticleBadge("Math")
        }
        Box(
            Modifier.fillMaxWidth().height(1.dp).background(colors.outlineVariant)
                .semantics { contentDescription = "已读 ${progress.percentLabel()}" },
        ) {
            if (progress > 0) Box(Modifier.fillMaxWidth(progress.toFloat()).height(1.dp).background(colors.primary))
        }
    }
}

@Composable
private fun ArticleBadge(label: String) {
    val colors = MaterialTheme.colorScheme
    Text(label, Modifier.clip(RoundedCornerShape(4.dp)).background(colors.surfaceContainerHighest)
        .padding(horizontal = 5.dp, vertical = 1.dp),
        color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
}

@Composable
internal fun SectionLabel(label: String, modifier: Modifier = Modifier) {
    Text(label, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
}
