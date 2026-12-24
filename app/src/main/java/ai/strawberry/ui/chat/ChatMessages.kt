package ai.strawberry.ui.chat

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.LoopEvent
import ai.strawberry.agent.SpawnProposal
import ai.strawberry.store.Approval
import ai.strawberry.store.ApprovalStatus
import ai.strawberry.store.StoredMessage
import ai.strawberry.ui.common.AgentVisual
import ai.strawberry.ui.components.AgentAvatar
import ai.strawberry.ui.markdown.MarkdownText
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.BitmapFactory
import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** One completed assistant answer, rendered as Markdown inside a left-aligned bubble. */
@Composable
internal fun AssistantMessageRow(
    content: String,
    speaker: String? = null,
    speakerVisual: AgentVisual? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start,
    ) {
        Column {
            if (!speaker.isNullOrBlank()) {
                Row(
                    modifier = Modifier
                        .padding(start = 4.dp, bottom = 6.dp)
                        .testTag("speaker-label"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (speakerVisual != null) {
                        AgentAvatar(
                            emoji = speakerVisual.emoji,
                            color = speakerVisual.color,
                            name = speakerVisual.name,
                            avatarPath = speakerVisual.avatarPath,
                            size = 22.dp,
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = speaker,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Surface(
                modifier = Modifier
                    .widthIn(max = 340.dp)
                    .testTag("assistant-message"),
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
            ) {
                MarkdownText(
                    content,
                    Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
    }
}

/** Inline approval card with fixed options; answered/expired/cancelled cards stay in place. */
@Composable
internal fun ApprovalCard(
    approval: Approval,
    speaker: String,
    highlighted: Boolean = false,
    speakerVisual: AgentVisual? = null,
    onOption: (String) -> Unit,
) {
    val proposal = remember(approval.id, approval.capability, approval.payload) {
        if (approval.capability == ai.strawberry.agent.Capability.SPAWN_AGENT.key) {
            SpawnProposal.fromJson(approval.payload)
        } else {
            null
        }
    }
    val statusLabel = when (approval.status) {
        ApprovalStatus.PENDING -> "Pending"
        ApprovalStatus.ANSWERED -> "Answered"
        ApprovalStatus.EXPIRED -> "Expired"
        ApprovalStatus.CANCELLED -> "Cancelled"
    }
    val kindLabel = when {
        approval.kind == ai.strawberry.store.ApprovalKind.ASK_USER -> "Question"
        approval.capability == ai.strawberry.agent.Capability.SPAWN_AGENT.key -> "New agent"
        else -> "Permission"
    }
    val accent = when (approval.status) {
        ApprovalStatus.PENDING -> MaterialTheme.colorScheme.primary
        ApprovalStatus.ANSWERED -> MaterialTheme.colorScheme.tertiary
        ApprovalStatus.EXPIRED, ApprovalStatus.CANCELLED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val borderColor = when (approval.status) {
        ApprovalStatus.PENDING -> MaterialTheme.colorScheme.primary.copy(
            alpha = if (highlighted) 1f else 0.5f,
        )
        ApprovalStatus.ANSWERED -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f)
        ApprovalStatus.EXPIRED, ApprovalStatus.CANCELLED -> MaterialTheme.colorScheme.outlineVariant
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start,
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 360.dp)
                .testTag("approval-card"),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(
                if (highlighted && approval.status == ApprovalStatus.PENDING) 2.dp else 1.dp,
                borderColor,
            ),
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 13.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (speakerVisual != null) {
                        AgentAvatar(
                            emoji = speakerVisual.emoji,
                            color = speakerVisual.color,
                            name = speakerVisual.name,
                            avatarPath = speakerVisual.avatarPath,
                            size = 30.dp,
                        )
                        Spacer(Modifier.width(9.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        if (speaker.isNotBlank()) {
                            Text(
                                text = speaker,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                            )
                        }
                        Text(
                            text = kindLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    StatusBadge(label = statusLabel, color = accent, pending = approval.status == ApprovalStatus.PENDING)
                }
                Spacer(Modifier.height(9.dp))
                Text(
                    text = approval.question,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (approval.status == ApprovalStatus.PENDING) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                if (proposal != null) {
                    Spacer(Modifier.height(10.dp))
                    SpawnProposalDetails(proposal)
                }
                when (approval.status) {
                    ApprovalStatus.PENDING -> {
                        Spacer(Modifier.height(10.dp))
                        approval.options.forEach { option ->
                            ApprovalOptionButton(
                                label = option,
                                muted = option == Approval.OPTION_CANCEL,
                                onClick = { onOption(option) },
                            )
                            Spacer(Modifier.height(6.dp))
                        }
                    }
                    ApprovalStatus.ANSWERED -> {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "Answered: ${approval.answer.orEmpty()}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    ApprovalStatus.CANCELLED -> {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "No action was taken.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    ApprovalStatus.EXPIRED -> {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "No longer waiting. Ask again if still needed.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(label: String, color: androidx.compose.ui.graphics.Color, pending: Boolean) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = color.copy(alpha = if (pending) 0.16f else 0.12f),
        border = BorderStroke(1.dp, color.copy(alpha = if (pending) 0.55f else 0.3f)),
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            color = if (pending) color else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

@Composable
private fun ApprovalOptionButton(
    label: String,
    muted: Boolean,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    val baseBorder = if (muted) {
        MaterialTheme.colorScheme.outlineVariant
    } else {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
    }
    Surface(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .semantics { role = Role.Button },
        shape = shape,
        color = if (muted) {
            MaterialTheme.colorScheme.surfaceContainerHigh
        } else {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
        },
        border = BorderStroke(
            if (focused) 2.dp else 1.dp,
            if (focused) MaterialTheme.colorScheme.primary else baseBorder,
        ),
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = if (muted) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.primary
            },
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun SpawnProposalDetails(proposal: SpawnProposal) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("spawn-proposal"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AgentAvatar(
                emoji = proposal.avatarEmoji,
                color = proposal.avatarColor,
                name = proposal.name,
                size = 38.dp,
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = proposal.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = proposal.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = "Private instructions",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = proposal.instructions,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Initial job",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = proposal.task,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** A quiet centered runtime notice (router fallback, limit reached). */
@Composable
internal fun SystemNoticeRow(content: String) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag("system-notice"),
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            text = content,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        )
    }
}

/**
 * Three-dot typing bubble: waves, aligns as a triangle, spins into a four-dot square, spins back.
 * Decorative only; respects the system animator scale.
 */
@Composable
internal fun TypingIndicator() {
    val context = LocalContext.current
    val animationsOn = remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }
    val progress = if (animationsOn) {
        val transition = rememberInfiniteTransition(label = "typing-dots")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                tween(TYPING_DOTS_CYCLE_MS, easing = LinearEasing),
            ),
            label = "typing-dots-progress",
        ).value
    } else {
        0.05f
    }
    val frame = typingDotsFrame(progress)
    val dotColor = MaterialTheme.colorScheme.primary

    Surface(
        modifier = Modifier.testTag("typing-indicator"),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Canvas(
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .size(width = 48.dp, height = 30.dp),
        ) {
            val unit = minOf(size.width, size.height) / 2f * 0.72f
            val centerX = size.width / 2f
            val centerY = size.height / 2f
            val dotRadius = 2.8.dp.toPx()
            frame.dots.forEach { dot ->
                drawCircle(
                    color = dotColor,
                    radius = dotRadius * dot.scale,
                    center = Offset(centerX + dot.x * unit, centerY + dot.y * unit),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun UserMessageRow(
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
