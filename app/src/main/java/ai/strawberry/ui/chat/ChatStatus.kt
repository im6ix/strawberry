package ai.strawberry.ui.chat

import ai.strawberry.agent.RunStatus
import ai.strawberry.ui.common.hostOf
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale

internal fun statusOf(feed: List<FeedItem>, answer: String, running: Boolean): String {
    if (running) {
        if (answer.isNotEmpty()) return RunStatus.FINALIZING
        val active = activeTool(feed)
        if (active != null) {
            return RunStatus.normalize(active.args.optString("status")) ?: RunStatus.THINKING
        }
        return RunStatus.THINKING
    }
    when {
        feed.lastOrNull() == FeedItem.Aborted -> return "stopped"
        feed.lastOrNull() is FeedItem.Failed -> return "failed"
    }
    val active = activeTool(feed)
    if (active != null) {
        return RunStatus.normalize(active.args.optString("status"))
            ?: RunStatus.THINKING
    }
    return RunStatus.THOUGHT
}

private fun activeTool(feed: List<FeedItem>): FeedItem.ToolStarted? {
    val lastStart = feed.indexOfLast { it is FeedItem.ToolStarted }
    if (lastStart < 0) return null
    val started = feed[lastStart] as FeedItem.ToolStarted
    val finished = feed.drop(lastStart + 1).any {
        it is FeedItem.ToolFinished && it.name == started.name
    }
    return started.takeUnless { finished }
}

internal fun statusLabel(status: String): String =
    status.replaceFirstChar { it.uppercase() }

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
    feed.forEachIndexed { index, item ->
        if (item is FeedItem.Stuck) {
            val resolved = feed.drop(index + 1).any {
                (it is FeedItem.Resumed && it.url == item.url) ||
                    (it is FeedItem.VisitFailed && it.url == item.url)
            }
            val pending = running && !resolved
            rows += FeedRow(
                label = if (pending) "Page needs you" else "Page needed you",
                detail = if (pending) "Tap to help" else hostOf(item.url),
                kind = RowKind.Problem,
                assistUrl = item.url.takeIf { pending },
                openUrl = item.url.takeIf { !pending },
            )
        }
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
internal fun RunStatusSteps(
    feed: List<FeedItem>,
    running: Boolean,
    onAssist: () -> Unit,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rows = feedRows(feed, running)
    Column(modifier.fillMaxWidth()) {
        rows.forEachIndexed { index, row ->
            val last = index == rows.lastIndex
            if (row.assistUrl != null) {
                StuckCard(row, last, onAssist)
            } else {
                FeedRowView(row, last, onOpenUrl)
            }
        }
    }
}

@Composable
private fun FeedRowView(
    row: FeedRow,
    isLast: Boolean,
    onOpenUrl: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .then(
                if (row.openUrl != null) {
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onOpenUrl(row.openUrl) }
                        .semantics { contentDescription = "Open page in browser" }
                } else {
                    Modifier
                },
            ),
        verticalAlignment = Alignment.Top,
    ) {
        FeedDot(row.kind, isLast)
        Spacer(Modifier.width(12.dp))
        Column(
            Modifier
                .weight(1f)
                .padding(bottom = if (isLast) 0.dp else 22.dp),
        ) {
            Text(
                text = row.label,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = if (row.kind == RowKind.Current) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = if (row.kind == RowKind.Done) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            row.detail?.let {
                Spacer(Modifier.height(3.dp))
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.68f),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun FeedDot(kind: RowKind, isLast: Boolean) {
    val dotColor = when (kind) {
        RowKind.Done -> MaterialTheme.colorScheme.tertiary
        RowKind.Current, RowKind.Problem -> MaterialTheme.colorScheme.primary
    }
    val lineColor = MaterialTheme.colorScheme.outlineVariant
    val current = kind == RowKind.Current
    Box(
        modifier = Modifier
            .width(22.dp)
            .fillMaxHeight()
            .drawBehind {
                if (!isLast) {
                    val x = size.width / 2f
                    drawLine(
                        color = lineColor,
                        start = Offset(x, 15.dp.toPx()),
                        end = Offset(x, size.height),
                        strokeWidth = 1.dp.toPx(),
                    )
                }
            },
    ) {
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .padding(top = if (current) 2.dp else 6.dp)
                .size(if (current) 16.dp else 8.dp)
                .clip(if (current) RoundedCornerShape(5.dp) else CircleShape)
                .background(dotColor),
        )
    }
}

@Composable
private fun StuckCard(row: FeedRow, isLast: Boolean, onAssist: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
        verticalAlignment = Alignment.Top,
    ) {
        FeedDot(row.kind, isLast)
        Spacer(Modifier.width(12.dp))
        Surface(
            onClick = onAssist,
            modifier = Modifier
                .weight(1f)
                .padding(bottom = if (isLast) 0.dp else 22.dp)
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


internal fun formatElapsed(seconds: Long): String =
    String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60)
