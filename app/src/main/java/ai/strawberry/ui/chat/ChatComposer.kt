package ai.strawberry.ui.chat

import ai.strawberry.net.ModelCatalog
import ai.strawberry.ui.components.ModelMenu
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File

@Composable
internal fun Composer(
    text: String,
    onTextChange: (String) -> Unit,
    attachment: StoredAttachment?,
    onAttach: () -> Unit,
    onRemoveAttachment: () -> Unit,
    modelId: String,
    onModel: (String) -> Unit,
    showModelPicker: Boolean = true,
    placeholder: String = "Ask Strawberry…",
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
                            text = placeholder,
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
            if (showModelPicker) {
                Box(Modifier.weight(1f, fill = false)) {
                    ModelPicker(modelId = modelId, onModel = onModel)
                }
            } else {
                Spacer(Modifier.weight(1f))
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
        ModelMenu(
            expanded = open,
            onDismissRequest = { open = false },
            onModel = {
                open = false
                onModel(it)
            },
        )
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

