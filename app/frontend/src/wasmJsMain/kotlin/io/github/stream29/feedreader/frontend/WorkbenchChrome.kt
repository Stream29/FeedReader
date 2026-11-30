package io.github.stream29.feedreader.frontend

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.fromKeyword
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stream29.feedreader.shared.AppPreferences
import io.github.stream29.feedreader.shared.FeedInputValidation
import io.github.stream29.feedreader.shared.FeedStatus
import kotlin.math.roundToInt

private val stripeWidth = 36.dp
private val splitterWidth = 5.dp
private val controlShape = RoundedCornerShape(4.dp)

internal enum class StripeSide { LEFT, RIGHT }

internal data class WorkbenchWidths(val left: Dp, val right: Dp, val leftRange: IntRange, val rightRange: IntRange)

internal fun workbenchWidths(viewport: Dp, prefs: AppPreferences): WorkbenchWidths {
    val leftOpen = prefs.leftToolWindow != null
    val rightOpen = prefs.rightToolWindow != null
    val splits = (if (leftOpen) 1 else 0) + (if (rightOpen) 1 else 0)
    val available = (viewport - stripeWidth * 2 - splitterWidth * splits).coerceAtLeast(0.dp)
    val budget = available - minOf(360.dp, available * .55f)
    val leftMin = if (leftOpen) FeedInputValidation.normalizeLeftPaneWidthDp(0).dp else 0.dp
    val rightMin = if (rightOpen) FeedInputValidation.normalizeRightPaneWidthDp(0).dp else 0.dp
    val leftWanted = if (leftOpen) prefs.leftPaneWidthDp.dp else 0.dp
    val rightWanted = if (rightOpen) prefs.rightPaneWidthDp.dp else 0.dp
    val minimum = leftMin + rightMin
    val wanted = leftWanted + rightWanted
    val (left, right) = when {
        budget >= wanted -> leftWanted to rightWanted
        budget >= minimum -> {
            val fraction = (budget - minimum) / (wanted - minimum)
            leftMin + (leftWanted - leftMin) * fraction to rightMin + (rightWanted - rightMin) * fraction
        }
        else -> leftMin * (budget / minimum) to rightMin * (budget / minimum)
    }
    // On a narrow window compress the layout without overwriting the saved widths.
    fun dragRange(current: Dp, min: Dp, max: Int, other: Dp): IntRange =
        if (current < min || min == 0.dp) IntRange.EMPTY
        else min.value.toInt()..minOf(max, (budget - other).value.toInt())
    return WorkbenchWidths(
        left, right,
        dragRange(left, leftMin, FeedInputValidation.normalizeLeftPaneWidthDp(Int.MAX_VALUE), right),
        dragRange(right, rightMin, FeedInputValidation.normalizeRightPaneWidthDp(Int.MAX_VALUE), left),
    )
}

internal fun Modifier.paneWidth(width: Dp): Modifier = width(width).fillMaxHeight().clipToBounds()

@Composable
internal fun ToolWindowStripe(side: StripeSide, content: @Composable StripeScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.width(stripeWidth).fillMaxHeight().background(colors.surfaceContainer)) {
        Box(
            Modifier.align(if (side == StripeSide.LEFT) Alignment.CenterEnd else Alignment.CenterStart)
                .width(1.dp).fillMaxHeight().background(colors.outlineVariant),
        )
        Column(
            Modifier.fillMaxSize().padding(top = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            StripeScope(side).content()
        }
    }
}

internal enum class ToolIcon(val label: String) { ARTICLES("文章"), FILTERS("筛选"), STRUCTURE("目录"), DETAILS("信息") }

internal class StripeScope(private val side: StripeSide) {
    @Composable
    fun StripeAction(icon: ToolIcon, active: Boolean, enabled: Boolean, marked: Boolean = false, onClick: () -> Unit) {
        val colors = MaterialTheme.colorScheme
        val interaction = remember { MutableInteractionSource() }
        val hovered by interaction.collectIsHoveredAsState()
        val focused by interaction.collectIsFocusedAsState()
        val ink = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant
        Box(
            Modifier.fillMaxWidth().height(36.dp)
                .selectable(selected = active, enabled = enabled, role = Role.Button,
                    interactionSource = interaction, indication = null, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier.fillMaxSize().padding(horizontal = 3.dp).clip(controlShape)
                    .background(when {
                        active -> colors.primaryContainer
                        hovered || focused -> colors.surfaceContainerHighest
                        else -> Color.Transparent
                    }),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                ToolGlyph(icon, ink)
                Text(icon.label, color = ink, style = MaterialTheme.typography.labelSmall, maxLines = 1)
            }
            if (active) Box(
                Modifier.align(if (side == StripeSide.LEFT) Alignment.CenterStart else Alignment.CenterEnd)
                    .width(3.dp).height(24.dp).clip(controlShape).background(colors.primary),
            )
            if (marked) Box(
                Modifier.align(Alignment.TopEnd).padding(top = 5.dp, end = 4.dp)
                    .size(5.dp).background(colors.primary, CircleShape),
            )
        }
    }
}

@Composable
private fun ToolGlyph(icon: ToolIcon, ink: Color) {
    Canvas(Modifier.size(14.dp)) {
        fun point(x: Int, y: Int) = Offset(size.width * x / 14, size.height * y / 14)
        fun line(x1: Int, y1: Int, x2: Int, y2: Int) =
            drawLine(ink, point(x1, y1), point(x2, y2), strokeWidth = 1.dp.toPx())
        when (icon) {
            ToolIcon.ARTICLES -> {
                drawRect(ink, point(2, 1), Size(size.width * 10 / 14, size.height * 12 / 14),
                    style = Stroke(1.dp.toPx()))
                for (y in 4..10 step 3) line(4, y, 10, y)
            }
            ToolIcon.FILTERS -> {
                line(1, 2, 13, 2)
                line(1, 2, 5, 7)
                line(13, 2, 9, 7)
                line(5, 7, 5, 12)
                line(5, 12, 9, 10)
                line(9, 10, 9, 7)
            }
            ToolIcon.STRUCTURE -> {
                line(2, 3, 12, 3)
                line(4, 5, 4, 11)
                line(4, 7, 12, 7)
                line(4, 11, 10, 11)
            }
            ToolIcon.DETAILS -> {
                drawCircle(ink, radius = 5.5.dp.toPx(), style = Stroke(1.dp.toPx()))
                drawCircle(ink, radius = .75.dp.toPx(), center = point(7, 4))
                line(7, 6, 7, 10)
            }
        }
    }
}

@Composable
internal fun ToolWindowPane(
    title: String,
    collapseLabel: String,
    onCollapse: () -> Unit,
    modifier: Modifier,
    tools: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.background(colors.surface)) {
        Column(Modifier.fillMaxWidth().height(30.dp).background(colors.surfaceContainerLow)) {
            Row(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 6.dp),
                Arrangement.spacedBy(3.dp), Alignment.CenterVertically,
            ) {
                Text(
                    title, Modifier.weight(1f).semantics { heading() }, color = colors.onSurface,
                    style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                tools()
                CompactAction("—", hint = collapseLabel, onClick = onCollapse)
            }
            HorizontalDivider(color = colors.outlineVariant)
        }
        content()
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun VerticalSplitter(
    width: Dp, range: IntRange, side: StripeSide, connected: Boolean, viewModel: FeedReaderViewModel,
) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    var dragging by remember { mutableStateOf(false) }
    var requestedDp by remember { mutableStateOf(0f) }
    var dragRange by remember { mutableStateOf(IntRange.EMPTY) }
    val state = rememberDraggableState { delta ->
        val dp = with(density) { delta.toDp().value }
        val signed = if (side == StripeSide.LEFT) dp else -dp
        requestedDp = (requestedDp + signed).coerceIn(dragRange.first.toFloat(), dragRange.last.toFloat())
        val widthDp = requestedDp.roundToInt()
        if (side == StripeSide.LEFT) viewModel.resizeLeftPane(widthDp) else viewModel.resizeRightPane(widthDp)
    }
    fun finishDrag() {
        if (dragging) {
            dragging = false
            viewModel.onOverlayClosed()
        }
    }
    DisposableEffect(viewModel) { onDispose { finishDrag() } }
    val canDrag = !range.isEmpty() && range.first < range.last && connected
    Box(
        Modifier.width(splitterWidth).fillMaxHeight()
            .then(if (canDrag) Modifier.pointerHoverIcon(PointerIcon.fromKeyword("col-resize")).hoverable(interactions) else Modifier)
            .draggable(
                state, Orientation.Horizontal, enabled = canDrag || dragging, startDragImmediately = true,
                onDragStarted = {
                    dragRange = range
                    requestedDp = width.value
                    if (!dragging) {
                        dragging = true
                        viewModel.onOverlayOpened()
                    }
                },
                onDragStopped = { finishDrag() },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.width(1.dp).fillMaxHeight().background(if (hovered || dragging) colors.primary else colors.outlineVariant))
    }
}

@Composable
internal fun CompactAction(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    active: Boolean = false,
    primary: Boolean = false,
    hint: String? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    val fill = when {
        !enabled -> Color.Transparent
        primary -> colors.primary
        active -> colors.primaryContainer
        hovered || focused -> colors.surfaceContainerHighest
        else -> Color.Transparent
    }
    val ink = when {
        !enabled -> colors.onSurfaceVariant.copy(alpha = .55f)
        primary -> colors.onPrimary
        active -> colors.onPrimaryContainer
        else -> colors.onSurface
    }
    Box(
        modifier.height(24.dp).widthIn(min = 24.dp).clip(controlShape).background(fill)
            .semantics {
                if (hint != null) contentDescription = hint
                if (active) selected = true
            }
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        OneLine(label, color = ink, small = false)
    }
}

@Composable
internal fun OneLine(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    small: Boolean = true,
) {
    Text(text, modifier, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis,
        style = if (small) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium)
}

@Composable
internal fun StatusDot(connected: Boolean) {
    val color = if (connected) Color(0xFF59A869) else Color(0xFFD9A343)
    Box(Modifier.size(6.dp).background(color, CircleShape))
}

@Composable
internal fun PaneMessage(title: String, subtitle: String = "", loading: Boolean = false) {
    Box(Modifier.fillMaxSize().padding(10.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
            if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Text(title, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleSmall,
                textAlign = TextAlign.Center)
            if (subtitle.isNotEmpty()) Text(
                subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
            )
        }
    }
}

internal val FeedStatus.label get() = if (this == FeedStatus.UNREAD) "未读" else "已归档"
internal fun Double.safeProgress(): Double = if (isFinite()) coerceIn(0.0, 1.0) else 0.0
internal fun Double.percentLabel(): String = "${(safeProgress() * 100).roundToInt()}%"
