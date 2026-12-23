package ai.strawberry.ui.chat

import ai.strawberry.ui.common.hostOf
import android.provider.Settings
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale

/** Six ordered stages; segments before the current one read completed. */
internal data class Stage(val label: String, val index: Int)

internal data class SegmentFill(val completed: Int, val current: Int)

/** The current segment trails the stage by one: Thinking lights the first, Reading sources the third. */
internal fun stageFill(stageIndex: Int): SegmentFill {
    val current = (stageIndex - 1).coerceIn(0, 5)
    return SegmentFill(completed = current, current = current)
}

internal fun stageOf(feed: List<FeedItem>, answer: String, running: Boolean): Stage {
    if (!running) return Stage("Stopped", 0)
    if (answer.isNotEmpty()) return Stage("Preparing answer", 5)
    val lastStart = feed.indexOfLast { it is FeedItem.ToolStarted }
    if (lastStart >= 0) {
        val started = feed[lastStart] as FeedItem.ToolStarted
        val finished = feed.drop(lastStart + 1).any { it is FeedItem.ToolFinished && it.name == started.name }
        if (!finished) {
            return when (started.name) {
                "web_search" -> Stage("Searching the web", 1)
                "visit" -> Stage("Opening pages", 2)
                "find_on_page" -> Stage("Reading sources", 3)
                else -> Stage("Thinking", 0)
            }
        }
        if (started.name == "visit") return Stage("Comparing findings", 4)
    }
    return Stage("Thinking", 0)
}

@Composable
internal fun StatusStrip(stage: Stage, running: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val animationsOn = remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }
    val pulse = if (running && animationsOn) {
        val transition = rememberInfiniteTransition(label = "stage-pulse")
        transition.animateFloat(
            initialValue = 1f,
            targetValue = 0.35f,
            animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
            label = "stage-alpha",
        ).value
    } else {
        1f
    }

    Column(modifier.fillMaxWidth().testTag("stage-strip")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(8.dp)
                    .testTag("stage-dot")
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = pulse)),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stage.label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Spacer(Modifier.height(12.dp))
        val fill = stageFill(stage.index)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            repeat(6) { index ->
                val color = when {
                    !running -> MaterialTheme.colorScheme.outlineVariant
                    index < fill.completed -> MaterialTheme.colorScheme.tertiary
                    index == fill.current -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.outlineVariant
                }
                Box(
                    Modifier
                        .width(28.dp)
                        .height(3.dp)
                        .testTag("stage-segment")
                        .clip(RoundedCornerShape(2.dp))
                        .background(color),
                )
            }
        }
    }
}

private enum class RowKind { Done, Current, Problem }

private data class FeedRow(
    val label: String,
    val detail: String? = null,
    val kind: RowKind = RowKind.Done,
    val assistUrl: String? = null,
    val openUrl: String? = null,
)

private fun feedRows(feed: List<FeedItem>, running: Boolean): List<FeedRow> {
    val rows = mutableListOf<FeedRow>()
    val visits = feed.filterIsInstance<FeedItem.Visiting>().map { it.url }.distinct().size
    val finished = feed.filterIsInstance<FeedItem.Done>().lastOrNull()
    val visited = finished?.visitedPages ?: visits
    val searches = feed.any { it is FeedItem.Searching } ||
        feed.any { it is FeedItem.ToolStarted && it.name == "web_search" }
    val hits = feed.filterIsInstance<FeedItem.ToolFinished>()
        .lastOrNull { it.name == "web_search" && it.hits != null }
        ?.hits
    val reads = feed.count { it is FeedItem.ToolStarted && it.name == "find_on_page" }

    val lastVisit = feed.filterIsInstance<FeedItem.Visiting>().lastOrNull()?.url
    if (searches) rows += FeedRow("Searched the web", hits?.let { "$it hits" })
    if (visits > 0 || feed.any { it is FeedItem.ToolStarted && it.name == "visit" }) {
        rows += FeedRow("Opened pages", "$visited", openUrl = lastVisit)
    }
    if (reads > 0) rows += FeedRow("Reading sources", "$reads / $visited")

    feed.filterIsInstance<FeedItem.VisitFailed>().forEach {
        rows += FeedRow("Page failed", "${hostOf(it.url)} · ${it.reason}", RowKind.Problem, openUrl = it.url)
    }
    feed.filterIsInstance<FeedItem.Interacting>().forEach {
        rows += FeedRow("Interacting", "${hostOf(it.url)} · ${it.action}", openUrl = it.url)
    }
    feed.filterIsInstance<FeedItem.Stuck>().forEach {
        rows += FeedRow("Page needs you", "Tap to help", RowKind.Problem, assistUrl = it.url)
    }
    feed.filterIsInstance<FeedItem.Resumed>().forEach {
        rows += FeedRow("Resumed", hostOf(it.url))
    }
    if (feed.any { it is FeedItem.WrapUpNotice }) rows += FeedRow("Wrapping up")
    if (finished != null) rows += FeedRow("Finished", "${finished.visitedPages} pages")
    if (feed.lastOrNull() == FeedItem.Aborted) rows += FeedRow("Stopped", null, RowKind.Problem)
    feed.filterIsInstance<FeedItem.Failed>().forEach {
        rows += FeedRow("Run failed", it.message, RowKind.Problem)
    }
    feed.filterIsInstance<FeedItem.ToolStarted>()
        .filter { it.name != "web_search" && it.name != "visit" && it.name != "find_on_page" }
        .forEach { rows += FeedRow("Used ${it.name}") }

    if (running && rows.isNotEmpty()) {
        rows[rows.lastIndex] = rows.last().copy(kind = RowKind.Current)
    }
    return rows
}

@Composable
internal fun ActivityFeed(
    feed: List<FeedItem>,
    running: Boolean,
    elapsedSeconds: Long,
    onAssist: () -> Unit,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rows = feedRows(feed, running)

    Column(modifier.fillMaxWidth()) {
        if (running) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Working",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = formatElapsed(elapsedSeconds),
                    modifier = Modifier.testTag("feed-timer"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(12.dp))
        }
        Column {
            rows.forEach { row ->
                if (row.assistUrl != null) {
                    StuckCard(row, onAssist)
                } else {
                    FeedRowView(row, onOpenUrl)
                }
            }
        }
    }
}

@Composable
private fun FeedRowView(row: FeedRow, onOpenUrl: (String) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (row.openUrl != null) {
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { row.openUrl?.let(onOpenUrl) }
                        .semantics { contentDescription = "Open page in browser" }
                } else {
                    Modifier
                },
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FeedDot(row.kind)
        Spacer(Modifier.width(10.dp))
        Text(
            text = row.label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = if (row.kind == RowKind.Current) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        row.detail?.let {
            Spacer(Modifier.width(12.dp))
            Text(
                text = it,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun FeedDot(kind: RowKind) {
    val color = when (kind) {
        RowKind.Done -> MaterialTheme.colorScheme.tertiary
        RowKind.Current, RowKind.Problem -> MaterialTheme.colorScheme.primary
    }
    val lineColor = MaterialTheme.colorScheme.outlineVariant
    Box(
        modifier = Modifier
            .width(16.dp)
            .height(30.dp)
            .drawBehind {
                drawLine(
                    color = lineColor,
                    start = Offset(4.dp.toPx(), 0f),
                    end = Offset(4.dp.toPx(), size.height),
                    strokeWidth = 1.dp.toPx(),
                )
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color),
        )
    }
}

@Composable
private fun StuckCard(row: FeedRow, onAssist: () -> Unit) {
    Row(Modifier.fillMaxWidth()) {
        FeedDot(row.kind)
        Spacer(Modifier.width(10.dp))
        Surface(
            onClick = onAssist,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "Page needs you. Tap to help" },
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                Text(
                    text = row.label,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = row.detail.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}


private fun formatElapsed(seconds: Long): String =
    String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60)
