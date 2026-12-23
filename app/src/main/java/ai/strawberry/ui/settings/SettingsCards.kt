package ai.strawberry.ui.settings

import ai.strawberry.net.ModelCatalog
import ai.strawberry.ui.components.Avatar
import ai.strawberry.ui.components.ModelMenu
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun ProfileCard(
    displayName: String,
    editing: Boolean,
    onEdit: () -> Unit,
    onSave: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val name = displayName.ifBlank { "You" }
    SettingsCard {
        if (editing) {
            var draft by remember { mutableStateOf(displayName) }
            EditorColumn {
                Field(
                    value = draft,
                    onValueChange = { draft = it },
                    description = "Display name",
                    placeholder = "Your name",
                )
                EditorButtons(
                    saveEnabled = true,
                    onSave = { onSave(draft) },
                    onCancel = onCancel,
                )
            }
        } else {
            FocusRow(description = "Edit display name", onClick = onEdit) {
                Avatar(name)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = name,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "Local profile · on this device",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Chevron()
            }
        }
    }
}

@Composable
internal fun AgentCard(
    hasApiKey: Boolean,
    defaultModelId: String,
    modelMenu: Boolean,
    editingKey: Boolean,
    onKey: () -> Unit,
    onSaveKey: (String) -> Unit,
    onCancelKey: () -> Unit,
    onModelMenu: (Boolean) -> Unit,
    onModel: (String) -> Unit,
) {
    val model = ModelCatalog.prettify(defaultModelId)
    SettingsCard {
        if (editingKey) {
            KeyEditor(onSave = onSaveKey, onCancel = onCancelKey)
        } else {
            FocusRow(description = "OpenCode Go API key", onClick = onKey) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "OpenCode Go API key",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = if (hasApiKey) MASK else "Not set",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Chevron()
            }
        }
        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 18.dp),
            color = MaterialTheme.colorScheme.outlineVariant,
        )
        Box {
            FocusRow(description = "Default model: $model", onClick = { onModelMenu(true) }) {
                Text(
                    text = "Default model",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = model,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(10.dp))
                Chevron("⌄")
            }
            ModelMenu(
                expanded = modelMenu,
                onDismissRequest = { onModelMenu(false) },
                onModel = onModel,
            )
        }
    }
}

@Composable
private fun KeyEditor(onSave: (String) -> Unit, onCancel: () -> Unit) {
    var draft by remember { mutableStateOf("") }
    var reveal by remember { mutableStateOf(false) }
    EditorColumn {
        Field(
            value = draft,
            onValueChange = { draft = it },
            description = "API key",
            placeholder = "sk-…",
            singleLine = true,
            visualTransformation = if (reveal) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = { reveal = !reveal },
                modifier = Modifier.semantics {
                    contentDescription = if (reveal) "Hide API key" else "Show API key"
                },
            ) {
                Text(
                    text = if (reveal) "Hide" else "Show",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onCancel) {
                Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(enabled = draft.isNotBlank(), onClick = { onSave(draft) }) {
                Text("Save", color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun EditorColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 14.dp),
        content = content,
    )
}

@Composable
private fun EditorButtons(
    saveEnabled: Boolean,
    onSave: () -> Unit,
    onCancel: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = onCancel) {
            Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(enabled = saveEnabled, onClick = onSave) {
            Text("Save", color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
internal fun SettingsCard(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column { content() }
    }
}

@Composable
internal fun FocusRow(
    description: String,
    onClick: () -> Unit,
    contentPadding: PaddingValues = PaddingValues(horizontal = 18.dp, vertical = 15.dp),
    background: Color? = null,
    content: @Composable RowScope.() -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .background(
                if (focused) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
                } else {
                    background ?: MaterialTheme.colorScheme.surface
                },
            )
            .padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
internal fun MenuRow(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
internal fun Chevron(glyph: String = "›") {
    Text(
        text = glyph,
        modifier = Modifier.clearAndSetSemantics {},
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
    )
}

@Composable
private fun Field(
    value: String,
    onValueChange: (String) -> Unit,
    description: String,
    placeholder: String,
    singleLine: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .semantics { contentDescription = description },
        textStyle = MaterialTheme.typography.bodyMedium.copy(
            color = MaterialTheme.colorScheme.onSurface,
        ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        singleLine = singleLine,
        visualTransformation = visualTransformation,
        decorationBox = { inner ->
            Box {
                if (value.isEmpty()) {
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
}

private const val MASK = "••••••••••••••••"
