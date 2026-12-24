package ai.strawberry.ui.chat

import ai.strawberry.net.ModelCatalog
import ai.strawberry.store.StoredMessage
import ai.strawberry.ui.common.AgentVisual
import ai.strawberry.ui.common.ImageStore
import ai.strawberry.ui.common.hostOf
import ai.strawberry.ui.components.AgentAvatar
import ai.strawberry.ui.components.CircleIconButton
import ai.strawberry.ui.components.GroupAvatar
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
): Boolean = needsVisionWarning(attachment, transcript, listOf(modelId))

/**
 * Same warning when a turn may use more than one model (a group runs its members under their own
 * model overrides), so any text-only model in the turn is worth flagging.
 */
internal fun needsVisionWarning(
    attachment: StoredAttachment?,
    transcript: List<StoredMessage>,
    modelIds: Collection<String>,
): Boolean =
    (attachment != null || transcript.any { it.role == "user" && it.attachmentPath != null }) &&
        modelIds.any { !ModelCatalog.visionSupported(it) }

/**
 * The conversation: stored transcript, typing animation while a run is active, compact stage
 * strip, activity feed, and a borderless composer. Long-pressing a prompt opens the message menu.
 */
@Composable
fun ChatScreen(
    vm: ChatViewModel,
    onBack: () -> Unit,
    onNewChat: () -> Unit,
    onAssist: () -> Unit,
    onOpenUrl: (String) -> Unit = {},
    onOpenBrowser: () -> Unit = {},
    onManage: () -> Unit = {},
) {
    val state by vm.state.collectAsState()
    var composerText by rememberSaveable { mutableStateOf("") }
    var attachment by remember { mutableStateOf<StoredAttachment?>(null) }
    var pendingDelete by remember { mutableStateOf<IndexedValue<StoredMessage>?>(null) }
    var visionPrompt by remember { mutableStateOf<String?>(null) }
    val focusRequester = remember { FocusRequester() }
    val context = LocalContext.current
    val elapsed = rememberElapsedSeconds(state.isRunning, state.runStartedAt)
    val listState = rememberLazyListState()

    BackHandler(onBack = onBack)

    val rows = state.transcript.withIndex()
        .filter {
            it.value.role == "user" || it.value.role == "assistant" ||
                it.value.role == "system" || it.value.role == "approval"
        }
    val focusedRowIndex = state.focusedApprovalId?.let { id ->
        rows.indexOfFirst { it.value.role == "approval" && it.value.approvalId == id }
    } ?: -1
    val showStrip = state.isRunning || state.feed.lastOrNull() == FeedItem.Aborted
    val showTyping = state.isRunning
    val showFeed = state.feed.isNotEmpty()
    val endIndex = rows.size - 1 + listOf(showStrip, showTyping, showFeed).count { it }
    var following by remember { mutableStateOf(true) }
    var autoScrolling by remember { mutableStateOf(false) }

    // Switching or starting a chat resets the composer and lands on the newest content.
    // A notification-opened chat leaves scrolling to the approval focus effect below.
    LaunchedEffect(state.chatId) {
        composerText = ""
        attachment = null
        pendingDelete = null
        visionPrompt = null
        following = true
        if (focusedRowIndex >= 0 || endIndex < 0) return@LaunchedEffect
        autoScrolling = true
        try {
            listState.scrollToItem(endIndex)
            listState.scrollToNewestEnd()
        } finally {
            autoScrolling = false
        }
    }

    // Approval notification taps scroll to their card without touching the composer draft,
    // and every tap (including the same card again) has a fresh request token.
    LaunchedEffect(state.chatId, state.focusedApprovalId, state.approvalFocusRequest) {
        if (state.focusedApprovalId == null || focusedRowIndex < 0) return@LaunchedEffect
        following = false
        autoScrolling = true
        try {
            listState.scrollToItem(focusedRowIndex)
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
    LaunchedEffect(rows.size, state.feed.size, state.isRunning) {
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
        if (vm.send(prompt, listOfNotNull(attachment))) {
            composerText = ""
            attachment = null
        }
    }

    fun requestSend() {
        if (state.isRunning) return
        val prompt = composerText.trim()
        if (prompt.isEmpty()) return
        val visionModelIds = if (state.isGroup) state.memberModelIds else listOf(state.modelId)
        if (needsVisionWarning(attachment, state.transcript, visionModelIds)) {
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
        val headerTitle = when {
            state.pendingNewAgent -> "New agent"
            state.isGroup -> state.threadTitle.ifBlank {
                state.groupMemberNames.joinToString(", ").ifBlank { "Group chat" }
            }
            state.agentName.isNotBlank() -> state.agentName
            else -> "Chat"
        }
        val headerSubtitle = when {
            state.isGroup -> "Group chat"
            headerTitle == "Chat" -> null
            else -> "Chat"
        }
        ChatHeader(
            title = headerTitle,
            subtitle = headerSubtitle,
            pendingNewAgent = state.pendingNewAgent,
            isGroup = state.isGroup,
            agentName = state.agentName,
            agentEmoji = state.agentEmoji,
            agentColor = state.agentColor,
            agentAvatarPath = state.agentAvatarPath,
            groupMembers = state.groupMembers,
            onBack = onBack,
            onManage = onManage,
            onOpenBrowser = onOpenBrowser,
            onNewChat = {
                composerText = ""
                attachment = null
                pendingDelete = null
                visionPrompt = null
                onNewChat()
            },
        )
        if (state.isGroup && state.groupMemberNames.isNotEmpty()) {
            Text(
                text = "Members: ${state.groupMemberNames.joinToString(" · ")}",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 8.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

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
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val assistantSpeakers = state.transcript
                .filter { it.role == "assistant" && it.senderAgentId != null }
                .mapNotNull { it.senderAgentId }
                .distinct()
            val showSpeakerLabels = state.isGroup || assistantSpeakers.size > 1
            items(rows, key = { it.index }) { indexed ->
                val message = indexed.value
                when (message.role) {
                    "user" -> UserMessageRow(
                        message = message,
                        onEdit = { content ->
                            vm.editMessage(indexed.index)
                            composerText = content
                            focusRequester.requestFocus()
                        },
                        onDelete = { pendingDelete = indexed },
                    )
                    "system" -> SystemNoticeRow(message.content)
                    "approval" -> {
                        val approval = message.approvalId?.let { id ->
                            state.approvals.firstOrNull { it.id == id }
                        }
                        if (approval != null) {
                            val visual = state.speakerVisuals[approval.requestingAgentId]
                            ApprovalCard(
                                approval = approval,
                                speaker = state.speakerNames[approval.requestingAgentId]
                                    ?: visual?.name
                                    ?: "Agent ${approval.requestingAgentId}",
                                highlighted = state.focusedApprovalId == approval.id,
                                speakerVisual = visual,
                                onOption = { option -> vm.answerApproval(approval.id, option) },
                            )
                        }
                    }
                    else -> {
                        val visual = message.senderAgentId?.let { state.speakerVisuals[it] }
                        val speaker = message.senderAgentId?.let { id ->
                            state.speakerNames[id] ?: visual?.name ?: "Agent $id"
                        }
                        AssistantMessageRow(
                            content = message.content,
                            speaker = if (showSpeakerLabels) speaker else null,
                            speakerVisual = if (showSpeakerLabels) visual else null,
                        )
                    }
                }
            }

            if (showStrip) {
                item {
                    StatusStrip(
                        stage = stageOf(state.feed, state.answer, state.isRunning),
                        running = state.isRunning,
                        modifier = Modifier.padding(top = 26.dp, start = 12.dp, end = 12.dp),
                    )
                }
            }

            if (showTyping) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 34.dp),
                        horizontalArrangement = Arrangement.Start,
                    ) {
                        TypingIndicator()
                    }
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
                        modifier = Modifier.padding(top = 26.dp, start = 12.dp, end = 12.dp),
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
            showModelPicker = !state.isGroup,
            placeholder = when {
                state.pendingNewAgent -> "Describe the agent you want…"
                state.isGroup -> "Message the group…"
                state.agentName.isNotBlank() && state.agentName != "Strawberry" ->
                    "Message ${state.agentName}…"
                else -> "Ask Strawberry…"
            },
            isRunning = state.isRunning,
            canSend = composerText.isNotBlank(),
            onSend = ::requestSend,
            onStop = vm::stop,
            focusRequester = focusRequester,
        )
    }

    pendingDelete?.let { pending ->
        val message = pending.value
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
                    state.chatId?.let { vm.deleteMessage(it, pending.index) }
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
private fun ChatHeader(
    title: String,
    subtitle: String?,
    pendingNewAgent: Boolean,
    isGroup: Boolean,
    agentName: String,
    agentEmoji: String,
    agentColor: String,
    agentAvatarPath: String,
    groupMembers: List<AgentVisual>,
    onBack: () -> Unit,
    onManage: () -> Unit,
    onOpenBrowser: () -> Unit,
    onNewChat: () -> Unit,
) {
    val canManage = !pendingNewAgent && (isGroup || agentName.isNotBlank())
    val manageDescription = if (isGroup) "Manage group: $title" else "Open agent: $agentName"
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .padding(horizontal = 12.dp),
    ) {
        CircleIconButton(
            glyph = "‹",
            description = "Back",
            onClick = onBack,
            modifier = Modifier.align(Alignment.CenterStart),
        )
        Row(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(start = 44.dp, end = if (isGroup || pendingNewAgent) 52.dp else 96.dp)
                .clip(RoundedCornerShape(12.dp))
                .then(
                    if (canManage) {
                        Modifier
                            .clickable(role = Role.Button, onClick = onManage)
                            .semantics { contentDescription = manageDescription }
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!pendingNewAgent) {
                if (isGroup) {
                    GroupAvatar(
                        title = title,
                        memberEmojis = groupMembers.map { it.emoji },
                        size = 32.dp,
                    )
                } else if (agentName.isNotBlank()) {
                    AgentAvatar(
                        emoji = agentEmoji,
                        color = agentColor,
                        name = agentName,
                        avatarPath = agentAvatarPath,
                        size = 32.dp,
                    )
                }
                Spacer(Modifier.width(8.dp))
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
        Row(
            modifier = Modifier.align(Alignment.CenterEnd),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircleIconButton(
                glyph = "◎",
                description = "Open browser",
                onClick = onOpenBrowser,
            )
            if (!isGroup && !pendingNewAgent) {
                Spacer(Modifier.width(8.dp))
                CircleIconButton(
                    glyph = "+",
                    description = "New chat",
                    onClick = onNewChat,
                )
            }
        }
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
private fun rememberElapsedSeconds(running: Boolean, startedAt: Long): Long {
    var elapsed by remember { mutableLongStateOf(0L) }
    LaunchedEffect(running, startedAt) {
        if (running && startedAt > 0L) {
            while (true) {
                elapsed = ((SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)) / 1_000
                delay(1_000)
            }
        } else {
            elapsed = 0L
        }
    }
    return elapsed
}


