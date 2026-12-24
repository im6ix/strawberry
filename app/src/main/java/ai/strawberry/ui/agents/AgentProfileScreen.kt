package ai.strawberry.ui.agents

import ai.strawberry.net.ModelCatalog
import ai.strawberry.store.Agent
import ai.strawberry.store.AgentAvatars
import ai.strawberry.store.ThreadKind
import ai.strawberry.ui.common.relativeTime
import ai.strawberry.ui.components.AgentAvatar
import ai.strawberry.ui.components.CircleIconButton
import ai.strawberry.ui.components.GroupAvatar
import ai.strawberry.ui.components.ScreenHeader
import ai.strawberry.ui.components.SectionLabel
import ai.strawberry.ui.components.StrawberryField
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Agent management: identity, private instructions, model override, threads, and deletion. */
@Composable
fun AgentProfileScreen(
    vm: AgentProfileViewModel,
    onBack: () -> Unit,
    onOpenThread: (Long) -> Unit,
    onDeleted: () -> Unit,
) {
    val state by vm.state.collectAsState()
    var editing by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { vm.refresh() }

    val agent = state.agent
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        ScreenHeader(
            title = if (editing) "Edit agent" else "Agent",
            onBack = onBack,
        ) {
            if (!editing && agent != null) {
                if (!state.isSupervisor) {
                    CircleIconButton(
                        glyph = "×",
                        description = "Delete agent",
                        onClick = { confirmDelete = true },
                    )
                    Spacer(Modifier.width(8.dp))
                }
                TextButton(
                    onClick = { editing = true },
                    modifier = Modifier.semantics { contentDescription = "Edit agent" },
                ) {
                    Text("Edit", color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        if (agent == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = state.error ?: "Agent not found.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Column
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag("agent-profile-list"),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        ) {
            if (editing) {
                item {
                    AgentEditor(
                        agent = agent,
                        onSave = { name, emoji, color, description, instructions, model ->
                            if (vm.save(name, emoji, color, description, instructions, model)) {
                                editing = false
                            }
                        },
                        onCancel = {
                            vm.clearError()
                            editing = false
                        },
                    )
                    Spacer(Modifier.height(18.dp))
                }
            } else {
                item {
                    AgentIdentityCard(agent = agent, isSupervisor = state.isSupervisor)
                    Spacer(Modifier.height(18.dp))
                }
                item {
                    SectionLabel("PRIVATE INSTRUCTIONS")
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Text(
                            text = agent.instructions.ifBlank { "No instructions yet." },
                            modifier = Modifier.padding(16.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (agent.instructions.isBlank()) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                    Spacer(Modifier.height(18.dp))
                }
                item {
                    SectionLabel("MODEL")
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Text(
                                text = agent.modelId?.takeIf { it.isNotBlank() }?.let(ModelCatalog::prettify)
                                    ?: "Uses default model",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            if (!agent.modelId.isNullOrBlank()) {
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = "Model override",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                }
                item {
                    SectionLabel("THREADS")
                    Spacer(Modifier.height(8.dp))
                }
                if (state.threads.isEmpty()) {
                    item {
                        Text(
                            text = "No conversations yet.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(state.threads, key = { it.id }) { row ->
                    AgentThreadRowView(
                        row = row,
                        agent = agent,
                        onClick = { onOpenThread(row.id) },
                    )
                    Spacer(Modifier.height(10.dp))
                }
            }
            state.error?.let { message ->
                item {
                    Text(
                        text = message,
                        modifier = Modifier.padding(vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }

    if (confirmDelete && agent != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete ${agent.name}?", style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "This cancels its schedules, pending approvals, and threads. This can't be undone.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    if (vm.delete()) onDeleted()
                }) {
                    Text("Delete", color = MaterialTheme.colorScheme.primary)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            containerColor = MaterialTheme.colorScheme.surface,
        )
    }
}

@Composable
private fun AgentIdentityCard(agent: Agent, isSupervisor: Boolean) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AgentAvatar(
                    emoji = agent.avatarEmoji,
                    color = agent.avatarColor,
                    name = agent.name,
                    avatarPath = agent.avatarPath,
                    size = 60.dp,
                    contentDescription = "${agent.name} avatar",
                )
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = agent.name,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (isSupervisor) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "Built-in supervisor",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            Text(
                text = agent.description.ifBlank { "No public description yet." },
                style = MaterialTheme.typography.bodyMedium,
                color = if (agent.description.isBlank()) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
            if (isSupervisor) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "Strawberry can't be deleted.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun AgentEditor(
    agent: Agent,
    onSave: (String, String, String, String, String, String?) -> Unit,
    onCancel: () -> Unit,
) {
    var name by remember(agent.id) { mutableStateOf(agent.name) }
    var emoji by remember(agent.id) { mutableStateOf(agent.avatarEmoji) }
    var color by remember(agent.id) { mutableStateOf(agent.avatarColor) }
    var description by remember(agent.id) { mutableStateOf(agent.description) }
    var instructions by remember(agent.id) { mutableStateOf(agent.instructions) }
    var modelId by remember(agent.id) { mutableStateOf(agent.modelId) }

    Column {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AgentAvatar(
                        emoji = emoji,
                        color = color,
                        name = name,
                        avatarPath = agent.avatarPath,
                        size = 52.dp,
                        contentDescription = "Avatar preview",
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = name.ifBlank { "New agent" },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Spacer(Modifier.height(14.dp))
                StrawberryField(
                    value = name,
                    onValueChange = { name = it },
                    description = "Agent name",
                    label = "Name",
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "Avatar emoji",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                EmojiPicker(selected = emoji, onSelect = { emoji = it })
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "Avatar color",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                ColorPicker(selected = color, onSelect = { color = it })
                Spacer(Modifier.height(14.dp))
                StrawberryField(
                    value = description,
                    onValueChange = { description = it },
                    description = "Agent description",
                    label = "Public description",
                    placeholder = "What this agent helps with",
                    singleLine = false,
                    minHeight = true,
                )
                Spacer(Modifier.height(12.dp))
                StrawberryField(
                    value = instructions,
                    onValueChange = { instructions = it },
                    description = "Agent instructions",
                    label = "Private instructions",
                    placeholder = "What to do, where, and when to report",
                    singleLine = false,
                    minHeight = true,
                )
                Spacer(Modifier.height(12.dp))
                AgentModelPicker(modelId = modelId, onModel = { modelId = it })
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onCancel) {
                        Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(
                        onClick = { onSave(name, emoji, color, description, instructions, modelId) },
                    ) {
                        Text("Save", color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
}

@Composable
private fun EmojiPicker(selected: String, onSelect: (String) -> Unit) {
    AgentAvatars.emojis.chunked(6).forEach { row ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            row.forEach { emoji ->
                val isSelected = emoji == selected
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(
                            if (isSelected) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                        )
                        .border(
                            if (isSelected) 2.dp else 1.dp,
                            if (isSelected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.outlineVariant
                            },
                            CircleShape,
                        )
                        .clickable(role = Role.Button) { onSelect(emoji) }
                        .semantics {
                            contentDescription = "Emoji $emoji"
                            this.selected = isSelected
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = emoji, style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
    }
}

@Composable
private fun ColorPicker(selected: String, onSelect: (String) -> Unit) {
    AgentAvatars.colors.chunked(6).forEach { row ->
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            row.forEach { hex ->
                val isSelected = hex.equals(selected, ignoreCase = true)
                val fill = runCatching { Color(android.graphics.Color.parseColor(hex)) }
                    .getOrDefault(MaterialTheme.colorScheme.primary)
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(fill)
                        .border(
                            if (isSelected) 3.dp else 1.dp,
                            if (isSelected) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.outlineVariant
                            },
                            CircleShape,
                        )
                        .clickable(role = Role.Button) { onSelect(hex) }
                        .semantics {
                            contentDescription = "Color $hex"
                            this.selected = isSelected
                        },
                )
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun AgentModelPicker(modelId: String?, onModel: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val models by ModelCatalog.availableFlow.collectAsState()
    val label = modelId?.takeIf { it.isNotBlank() }?.let(ModelCatalog::prettify) ?: "Default"
    Box {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .clickable(role = Role.Button) { open = true }
                .semantics { contentDescription = "Agent model: $label" }
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Text(
                text = "Model",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = if (modelId.isNullOrBlank()) "Uses default model" else label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            DropdownMenuItem(
                text = {
                    Text(
                        text = "Use default model",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                },
                onClick = {
                    open = false
                    onModel(null)
                },
            )
            models.forEach { model ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = model.display,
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
private fun AgentThreadRowView(row: AgentThreadRow, agent: Agent, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = "Open thread: ${row.title}" },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (row.isGroup) {
                GroupAvatar(title = row.title, size = 36.dp)
            } else {
                AgentAvatar(
                    emoji = agent.avatarEmoji,
                    color = agent.avatarColor,
                    name = agent.name,
                    avatarPath = agent.avatarPath,
                    size = 36.dp,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = row.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = when {
                            row.isGroup -> {
                                val members = row.memberNames.joinToString(", ")
                                if (members.isBlank()) "Group chat" else "Group · $members"
                            }
                            row.isMain -> "Main chat"
                            else -> "Direct chat"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (row.updatedAt > 0L) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = relativeTime(row.updatedAt),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (row.preview.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = row.preview,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
