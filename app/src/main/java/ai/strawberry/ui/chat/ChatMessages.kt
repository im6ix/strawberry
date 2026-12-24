package ai.strawberry.ui.chat

import ai.strawberry.agent.Capability
import ai.strawberry.agent.SpawnProposal
import ai.strawberry.store.Approval
import ai.strawberry.store.ApprovalStatus
import ai.strawberry.store.StoredMessage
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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** One completed assistant answer, rendered as Markdown inside a left-aligned bubble. */
@Composable
internal fun AssistantMessageRow(content: String, speaker: String? = null) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start,
    ) {
        Column {
            if (!speaker.isNullOrBlank()) {
                Text(
                    text = speaker,
                    modifier = Modifier.padding(start = 6.dp, bottom = 4.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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


/** Inline approval card with fixed option buttons; answered/expired cards stay in place. */
@Composable
internal fun ApprovalCard(
    approval: Approval,
    speaker: String,
    highlighted: Boolean = false,
    onOption: (String) -> Unit,
) {
    val proposal = remember(approval.id, approval.capability, approval.payload) {
        if (approval.capability == Capability.SPAWN_AGENT.key) SpawnProposal.fromJson(approval.payload) else null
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
            border = androidx.compose.foundation.BorderStroke(
                if (highlighted) 2.dp else 1.dp,
                MaterialTheme.colorScheme.primary.copy(alpha = if (highlighted) 1f else 0.45f),
            ),
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                if (speaker.isNotBlank()) {
                    Text(
                        text = speaker,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                }
                Text(
                    text = approval.question,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (proposal != null) {
                    Spacer(Modifier.height(10.dp))
                    SpawnProposalDetails(proposal)
                }
                Spacer(Modifier.height(8.dp))
                when (approval.status) {
                    ApprovalStatus.PENDING -> {
                        approval.options.forEach { option ->
                            TextButton(
                                onClick = { onOption(option) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = option,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (option == ai.strawberry.store.Approval.OPTION_CANCEL) {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                )
                            }
                        }
                    }
                    ApprovalStatus.ANSWERED -> Text(
                        text = "Answered: ${approval.answer.orEmpty()}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    ApprovalStatus.CANCELLED -> Text(
                        text = "Cancelled",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ApprovalStatus.EXPIRED -> Text(
                        text = "Expired",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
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
            Text(
                text = proposal.avatarEmoji,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = proposal.name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = proposal.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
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

