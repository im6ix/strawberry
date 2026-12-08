package ai.strawberry.ui

import ai.strawberry.net.ModelCatalog
import ai.strawberry.store.StoredMessage
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect

/**
 * True when the send would carry an image the chosen model may not read: the composer's new
 * attachment or any image already stored in this chat's history (history rides every send).
 */
internal fun needsVisionWarning(
    attachment: StoredAttachment?,
    transcript: List<StoredMessage>,
    modelId: String,
): Boolean =
    (attachment != null || transcript.any { it.role == "user" && it.attachmentPath != null }) &&
        !ModelCatalog.visionSupported(modelId)

/**
 * The conversation: stored transcript + live answer, compact stage strip, activity feed,
 * and a borderless composer. Long-pressing a prompt opens the message menu.
 */
@Composable
fun ChatScreen(
    vm: ChatViewModel,
    onBack: () -> Unit,
    onNewChat: () -> Unit,
    onAssist: () -> Unit,
    onOpenUrl: (String) -> Unit = {},
    onOpenBrowser: () -> Unit = {},
) {
    val state by vm.state.collectAsState()
    var composerText by rememberSaveable { mutableStateOf("") }
    var attachment by remember { mutableStateOf<StoredAttachment?>(null) }
    var pendingDelete by remember { mutableStateOf<StoredMessage?>(null) }
    var visionPrompt by remember { mutableStateOf<String?>(null) }
    val focusRequester = remember { FocusRequester() }
    val context = LocalContext.current
    val elapsed = rememberElapsedSeconds(state.isRunning)
    val listState = rememberLazyListState()

    BackHandler(onBack = onBack)

    val rows = state.transcript.filter { it.role == "user" || it.role == "assistant" }
    val showStrip = state.isRunning || state.feed.lastOrNull() == FeedItem.Aborted
    val showAnswer = state.isRunning && state.answer.isNotEmpty()
    val showFeed = state.feed.isNotEmpty()
    val endIndex = rows.size - 1 + listOf(showStrip, showAnswer, showFeed).count { it }
    var following by remember { mutableStateOf(true) }
    var autoScrolling by remember { mutableStateOf(false) }

    // Opening a chat lands on its newest content.
    LaunchedEffect(state.chatId) {
        following = true
        if (endIndex < 0) return@LaunchedEffect
        autoScrolling = true
        try {
            listState.scrollToItem(endIndex)
            listState.scrollToNewestEnd()
        } finally {
            autoScrolling = false
        }
    }

    // Honest bottom detection: any remaining scrollable distance means the user is not at the end.
    LaunchedEffect(listState) {
        snapshotFlow { listState.canScrollForward to listState.isScrollInProgress }
            .collect { (canScroll, scrolling) ->
                when {
                    !canScroll -> following = true
                    scrolling && !autoScrolling -> following = false
                }
            }
    }

    // Follow updates only while pinned to the bottom; keep the bottom edge in view.
    LaunchedEffect(rows.size, state.answer.length, state.feed.size, state.isRunning) {
        if (!following || endIndex < 0) return@LaunchedEffect
        autoScrolling = true
        try {
            listState.scrollToNewestEnd()
        } finally {
            autoScrolling = false
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            ImageStore.save(context, uri)?.let { (path, mime) -> attachment = StoredAttachment(path, mime) }
        }
    }

    fun commitSend(prompt: String) {
        vm.send(prompt, listOfNotNull(attachment))
        composerText = ""
        attachment = null
    }

    fun requestSend() {
        if (state.isRunning) return
        val prompt = composerText.trim()
        if (prompt.isEmpty()) return
        if (needsVisionWarning(attachment, state.transcript, state.modelId)) {
            visionPrompt = prompt
        } else {
            commitSend(prompt)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        ChatHeader(onBack = onBack, onNewChat = onNewChat, onOpenBrowser = onOpenBrowser)

        // A pending hand-off can outlive the chat that raised it; keep a way back to Assist.
        state.assistRequest?.takeIf { request ->
            state.feed.none { it is FeedItem.Stuck }
        }?.let { request ->
            PendingAssistBanner(
                url = request.url,
                onClick = {
                    vm.onAssistTapped()
                    onAssist()
                },
            )
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .testTag("chat-list"),
            contentPadding = PaddingValues(horizontal = 28.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            itemsIndexed(rows) { _, message ->
                if (message.role == "user") {
                    UserMessageRow(
                        message = message,
                        onEdit = { content ->
                            vm.editMessage("user", content)
                            composerText = content
                            focusRequester.requestFocus()
                        },
                        onDelete = { pendingDelete = it },
                    )
                } else {
                    MarkdownText(message.content, Modifier.fillMaxWidth())
                }
            }

            // While streaming the live document stands in for the transcript row the VM appends on completion.
            if (showStrip) {
                item {
                    StatusStrip(
                        stage = stageOf(state.feed, state.answer, state.isRunning),
                        running = state.isRunning,
                        modifier = Modifier.padding(top = 26.dp),
                    )
                }
            }

            if (showAnswer) {
                item {
                    MarkdownText(
                        state.answer,
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 34.dp),
                    )
                }
            }

            if (showFeed) {
                item {
                    ActivityFeed(
                        feed = state.feed,
                        running = state.isRunning,
                        elapsedSeconds = elapsed,
                        onAssist = {
                            vm.onAssistTapped()
                            onAssist()
                        },
                        onOpenUrl = onOpenUrl,
                        modifier = Modifier.padding(top = 26.dp),
                    )
                }
            }
        }

        Composer(
            text = composerText,
            onTextChange = { composerText = it },
            attachment = attachment,
            onAttach = {
                if (attachment == null) {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }
            },
            onRemoveAttachment = { attachment = null },
            modelId = state.modelId,
            onModel = vm::setModel,
            isRunning = state.isRunning,
            canSend = composerText.isNotBlank(),
            onSend = ::requestSend,
            onStop = vm::stop,
            focusRequester = focusRequester,
        )
    }

    pendingDelete?.let { message ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete message?", style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "This removes the message from this chat.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    state.chatId?.let { vm.deleteMessage(it, message.role, message.content) }
                    pendingDelete = null
                }) {
                    Text("Delete", color = MaterialTheme.colorScheme.primary)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            containerColor = MaterialTheme.colorScheme.surface,
        )
    }

    visionPrompt?.let { prompt ->
        AlertDialog(
            onDismissRequest = { visionPrompt = null },
            title = { Text("This model may not see images", style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "This chat includes images the model may not be able to read. Send anyway?",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    visionPrompt = null
                    commitSend(prompt)
                }) {
                    Text("Send", color = MaterialTheme.colorScheme.primary)
                }
            },
            dismissButton = {
                TextButton(onClick = { visionPrompt = null }) {
                    Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            containerColor = MaterialTheme.colorScheme.surface,
        )
    }
}

@Composable
private fun PendingAssistBanner(url: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 28.dp)
            .padding(bottom = 8.dp)
            .testTag("assist-banner")
            .semantics { contentDescription = "Page needs you. Tap to help" },
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Page needs you",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = hostOf(url),
                modifier = Modifier.padding(start = 12.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ChatHeader(onBack: () -> Unit, onNewChat: () -> Unit, onOpenBrowser: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .padding(horizontal = 16.dp),
    ) {
        RoundIconButton(
            glyph = "‹",
            description = "Back",
            onClick = onBack,
            modifier = Modifier.align(Alignment.CenterStart),
        )
        Text(
            text = "Chat",
            modifier = Modifier.align(Alignment.Center),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Row(
            modifier = Modifier.align(Alignment.CenterEnd),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RoundIconButton(
                glyph = "◎",
                description = "Open browser",
                onClick = onOpenBrowser,
            )
            Spacer(Modifier.width(8.dp))
            RoundIconButton(
                glyph = "+",
                description = "New chat",
                onClick = onNewChat,
            )
        }
    }
}

@Composable
private fun RoundIconButton(
    glyph: String,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val ring = if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    Box(
        modifier = modifier
            .size(40.dp)
            .clip(CircleShape)
            .onFocusChanged { focused = it.isFocused }
            .border(1.dp, ring, CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = glyph,
            modifier = Modifier.clearAndSetSemantics {},
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UserMessageRow(
    message: StoredMessage,
    onEdit: (String) -> Unit,
    onDelete: (StoredMessage) -> Unit,
) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    var actionsFocused by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            // 28dp visual, 48dp interactive bounds: the menu button is the non-long-press path.
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .onFocusChanged { actionsFocused = it.isFocused }
                    .clickable { menu = true }
                    .semantics { contentDescription = "Message actions" },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .then(
                            if (actionsFocused) {
                                Modifier.border(1.dp, MaterialTheme.colorScheme.primary, CircleShape)
                            } else {
                                Modifier
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "···",
                        modifier = Modifier.clearAndSetSemantics {},
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                    )
                }
            }
            DropdownMenu(
                expanded = menu,
                onDismissRequest = { menu = false },
                containerColor = MaterialTheme.colorScheme.surface,
            ) {
                MenuItem("✎", "Edit") {
                    menu = false
                    onEdit(message.content)
                }
                MenuItem("⧉", "Copy") {
                    menu = false
                    context.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("Message", message.content))
                }
                MenuItem("↗", "Share") {
                    menu = false
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, message.content)
                    }
                    context.startActivity(Intent.createChooser(share, null))
                }
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 4.dp),
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
                DropdownMenuItem(
                    text = {
                        Text(
                            "Delete",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    },
                    leadingIcon = {
                        Text(
                            "✕",
                            modifier = Modifier.clearAndSetSemantics {},
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = {
                        menu = false
                        onDelete(message)
                    },
                )
            }
        }
        Spacer(Modifier.width(6.dp))
        Surface(
            modifier = Modifier
                .widthIn(max = 300.dp)
                .combinedClickable(onClick = {}, onLongClick = { menu = true }),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                Modifier
                    .testTag("user-message")
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                message.attachmentPath?.let { path ->
                    val bitmap = remember(path) { BitmapFactory.decodeFile(path) }
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "Attached image",
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 160.dp)
                                .clip(RoundedCornerShape(12.dp)),
                            contentScale = ContentScale.Crop,
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                }
                Text(
                    text = message.content,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun MenuItem(glyph: String, label: String, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(label, style = MaterialTheme.typography.bodyMedium) },
        leadingIcon = {
            Text(
                glyph,
                modifier = Modifier.clearAndSetSemantics {},
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        onClick = onClick,
    )
}

/** Six ordered stages; segments before the current one read completed. */
private data class Stage(val label: String, val index: Int)

internal data class SegmentFill(val completed: Int, val current: Int)

/** The current segment trails the stage by one: Thinking lights the first, Reading sources the third. */
internal fun stageFill(stageIndex: Int): SegmentFill {
    val current = (stageIndex - 1).coerceIn(0, 5)
    return SegmentFill(completed = current, current = current)
}

private fun stageOf(feed: List<FeedItem>, answer: String, running: Boolean): Stage {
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
private fun StatusStrip(stage: Stage, running: Boolean, modifier: Modifier = Modifier) {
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
private fun ActivityFeed(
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

@Composable
private fun Composer(
    text: String,
    onTextChange: (String) -> Unit,
    attachment: StoredAttachment?,
    onAttach: () -> Unit,
    onRemoveAttachment: () -> Unit,
    modelId: String,
    onModel: (String) -> Unit,
    isRunning: Boolean,
    canSend: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    focusRequester: FocusRequester,
) {
    var removeFocused by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .imePadding(),
    ) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        attachment?.let { file ->
            Row(
                modifier = Modifier
                    .padding(horizontal = 28.dp)
                    .padding(top = 12.dp)
                    .widthIn(max = 300.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(start = 12.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = File(file.path).name,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .onFocusChanged { removeFocused = it.isFocused }
                        .clickable(onClick = onRemoveAttachment)
                        .then(
                            if (removeFocused) {
                                Modifier.border(1.dp, MaterialTheme.colorScheme.primary, CircleShape)
                            } else {
                                Modifier
                            },
                        )
                        .semantics { contentDescription = "Remove attachment" },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "×",
                        modifier = Modifier.clearAndSetSemantics {},
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        BasicTextField(
            value = text,
            onValueChange = onTextChange,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 80.dp, max = 220.dp)
                .padding(horizontal = 28.dp)
                .padding(top = 16.dp, bottom = 8.dp)
                .focusRequester(focusRequester)
                .semantics { contentDescription = "Message" },
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            decorationBox = { inner ->
                Box {
                    if (text.isEmpty()) {
                        Text(
                            text = "Ask Strawberry to find something…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                        )
                    }
                    inner()
                }
            },
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 28.dp)
                .padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AttachButton(enabled = attachment == null, onClick = onAttach)
            Spacer(Modifier.width(10.dp))
            Box(Modifier.weight(1f, fill = false)) {
                ModelPicker(modelId = modelId, onModel = onModel)
            }
            Spacer(Modifier.width(10.dp))
            SendStop(
                isRunning = isRunning,
                canSend = canSend,
                onSend = onSend,
                onStop = onStop,
            )
        }
    }
}

@Composable
private fun AttachButton(enabled: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = CircleShape
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface)
            .onFocusChanged { focused = it.isFocused }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .then(
                if (focused) Modifier.border(1.dp, MaterialTheme.colorScheme.primary, shape) else Modifier,
            )
            .semantics { contentDescription = "Attach image" },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "+",
            modifier = Modifier.clearAndSetSemantics {},
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.4f),
        )
    }
}

@Composable
private fun ModelPicker(modelId: String, onModel: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(18.dp)
    val label = ModelCatalog.prettify(modelId)

    Box {
        Row(
            modifier = Modifier
                .clip(shape)
                .background(MaterialTheme.colorScheme.surface)
                .onFocusChanged { focused = it.isFocused }
                .clickable(role = Role.Button) { open = true }
                .then(
                    if (focused) Modifier.border(1.dp, MaterialTheme.colorScheme.primary, shape) else Modifier,
                )
                .semantics { contentDescription = "Model: $label" }
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.tertiary),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = "⌄",
                modifier = Modifier.clearAndSetSemantics {},
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            ModelCatalog.available.forEach { model ->
                DropdownMenuItem(
                    text = {
                        Text(
                            model.display,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    },
                    onClick = {
                        open = false
                        onModel(model.id)
                    },
                )
            }
        }
    }
}

@Composable
private fun SendStop(
    isRunning: Boolean,
    canSend: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val enabled = isRunning || canSend
    val shape = if (isRunning) RoundedCornerShape(12.dp) else RoundedCornerShape(20.dp)

    Box(
        modifier = Modifier
            .size(width = if (isRunning) 40.dp else 56.dp, height = 40.dp)
            .clip(shape)
            .background(
                if (enabled) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
                },
            )
            .onFocusChanged { focused = it.isFocused }
            .clickable(enabled = enabled, role = Role.Button) {
                if (isRunning) onStop() else onSend()
            }
            .then(
                if (focused) Modifier.border(1.dp, MaterialTheme.colorScheme.onPrimary, shape) else Modifier,
            )
            .semantics { contentDescription = if (isRunning) "Stop" else "Send" },
        contentAlignment = Alignment.Center,
    ) {
        if (isRunning) {
            Box(
                Modifier
                    .size(14.dp)
                    .testTag("stop-square")
                    .clip(RoundedCornerShape(3.dp))
                    .background(MaterialTheme.colorScheme.onPrimary),
            )
        } else {
            Text(
                text = "↑",
                modifier = Modifier.clearAndSetSemantics {},
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onPrimary,
            )
        }
    }
}

/** Keeps the bottom edge in view even when the newest answer or feed is one tall item. */
private suspend fun LazyListState.scrollToNewestEnd() {
    withFrameNanos { }
    while (canScrollForward) {
        val before = firstVisibleItemIndex to firstVisibleItemScrollOffset
        val viewport = layoutInfo.viewportSize.height
        if (viewport <= 0) return
        scrollBy(viewport.toFloat())
        if (before == (firstVisibleItemIndex to firstVisibleItemScrollOffset)) return
    }
}

@Composable
private fun rememberElapsedSeconds(running: Boolean): Long {
    var elapsed by remember { mutableLongStateOf(0L) }
    LaunchedEffect(running) {
        if (running) {
            val start = SystemClock.elapsedRealtime()
            elapsed = 0
            while (true) {
                elapsed = (SystemClock.elapsedRealtime() - start) / 1000
                delay(1_000)
            }
        }
    }
    return elapsed
}

private fun formatElapsed(seconds: Long): String =
    String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60)

private fun hostOf(url: String): String =
    runCatching { java.net.URI(url).host }.getOrNull() ?: url
