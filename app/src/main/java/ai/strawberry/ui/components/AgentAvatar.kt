package ai.strawberry.ui.components

import ai.strawberry.store.AgentAvatars
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.io.File

private val HEX_COLOR = Regex("#[0-9A-Fa-f]{6}")

/** Parses a stored hex palette color, falling back to the deterministic monochrome palette. */
internal fun resolveAvatarColor(hex: String?, seed: String): Color {
    val clean = hex?.trim().orEmpty()
    val value = if (HEX_COLOR.matches(clean)) clean else AgentAvatars.pick(seed.ifBlank { "Agent" }).color
    return Color(AgentAvatars.monochromeArgb(value))
}

/** Squircle agent avatar: optional photo override, otherwise emoji on its tinted identity color. */
@Composable
internal fun AgentAvatar(
    emoji: String,
    color: String,
    name: String,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    avatarPath: String? = null,
    contentDescription: String? = null,
) {
    val tint = resolveAvatarColor(color, name)
    val bitmap = remember(avatarPath) {
        avatarPath
            ?.takeIf { it.isNotBlank() && File(it).isFile }
            ?.let { path -> runCatching { BitmapFactory.decodeFile(path) }.getOrNull() }
            ?.asImageBitmap()
    }
    val shape = RoundedCornerShape(size * 0.32f)
    val accessible = if (contentDescription != null) {
        modifier
            .size(size)
            .clip(shape)
            .testTag("agent-avatar")
            .semantics { this.contentDescription = contentDescription }
    } else {
        modifier
            .size(size)
            .clip(shape)
            .testTag("agent-avatar")
    }
    Box(
        modifier = accessible
            .then(
                if (bitmap == null) {
                    Modifier
                        .background(tint.copy(alpha = 0.22f))
                        .border(1.dp, tint.copy(alpha = 0.55f), shape)
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                modifier = Modifier.size(size).clip(shape),
                contentScale = ContentScale.Crop,
            )
        } else {
            val glyph = emoji.ifBlank { name.trim().take(1).uppercase().ifBlank { "?" } }
            Text(
                text = glyph,
                style = if (size >= 36.dp) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Clip,
            )
        }
    }
}

/** Group identity chip: shared group glyph with a deterministic tint and member a11y summary. */
@Composable
internal fun GroupAvatar(
    title: String,
    modifier: Modifier = Modifier,
    memberEmojis: List<String> = emptyList(),
    size: Dp = 40.dp,
) {
    val tint = resolveAvatarColor(null, title.ifBlank { "Group" })
    val description = if (memberEmojis.isEmpty()) {
        "Group avatar for ${title.ifBlank { "group" }}"
    } else {
        "Group avatar for ${title.ifBlank { "group" }}: ${memberEmojis.joinToString(" ")}"
    }
    val shape = RoundedCornerShape(size * 0.32f)
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(tint.copy(alpha = 0.22f))
            .border(1.dp, tint.copy(alpha = 0.55f), shape)
            .semantics { contentDescription = description }
            .testTag("group-avatar"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "👥",
            modifier = Modifier.clearAndSetSemantics {},
            style = if (size >= 36.dp) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
        )
    }
}
