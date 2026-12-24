package ai.strawberry.ui.memory

import ai.strawberry.store.MemoryEntry
import ai.strawberry.store.MemorySource
import ai.strawberry.ui.common.relativeTime
import ai.strawberry.ui.components.AgentAvatar
import ai.strawberry.ui.components.ScreenHeader
import ai.strawberry.ui.components.StrawberryField
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.items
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Memory: shared facts plus every agent's private rules, editable and deletable inline. */
@Composable
fun MemoryScreen(
    vm: MemoryViewModel,
    onBack: () -> Unit,
) {
    val state by vm.state.collectAsState()
    var editingId by remember { mutableStateOf<Long?>(null) }
    var draft by remember { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<MemoryEntry?>(null) }
    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { vm.refresh() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        ScreenHeader(title = "Memory", onBack = onBack)
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag("memory-list"),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        ) {
            item {
                Text(
                    text = "Shared memory",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Facts and preferences every agent knows.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
            }
            if (state.shared.isEmpty()) {
                item {
                    EmptyMemory("No shared memory yet.")
                    Spacer(Modifier.height(18.dp))
                }
            } else {
                items(state.shared, key = { "shared-${it.id}" }) { entry ->
                    MemoryEntryCard(
                        entry = entry,
                        editing = editingId == entry.id,
                        draft = draft,
                        onDraft = { draft = it },
                        onEdit = {
                            editingId = entry.id
                            draft = entry.text
                        },
                        onCancel = { editingId = null },
                        onSave = {
                            if (vm.update(entry.id, draft)) editingId = null
                        },
                        onDelete = { pendingDelete = entry },
                    )
                    Spacer(Modifier.height(10.dp))
                }
                item { Spacer(Modifier.height(8.dp)) }
            }

            state.groups.forEach { group ->
                item(key = "agent-${group.agent.id}") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AgentAvatar(
                            emoji = group.agent.avatarEmoji,
                            color = group.agent.avatarColor,
                            name = group.agent.name,
                            avatarPath = group.agent.avatarPath,
                            size = 32.dp,
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = group.agent.name,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            if (group.agent.isSupervisor) {
                                Text(
                                    text = "Supervisor · private memory",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                if (group.entries.isEmpty()) {
                    item(key = "agent-empty-${group.agent.id}") {
                        EmptyMemory("No private memory yet.")
                        Spacer(Modifier.height(12.dp))
                    }
                } else {
                    items(group.entries, key = { "agent-${group.agent.id}-${it.id}" }) { entry ->
                        MemoryEntryCard(
                            entry = entry,
                            editing = editingId == entry.id,
                            draft = draft,
                            onDraft = { draft = it },
                            onEdit = {
                                editingId = entry.id
                                draft = entry.text
                            },
                            onCancel = { editingId = null },
                            onSave = {
                                if (vm.update(entry.id, draft)) editingId = null
                            },
                            onDelete = { pendingDelete = entry },
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    item(key = "agent-spacer-${group.agent.id}") { Spacer(Modifier.height(8.dp)) }
                }
            }
        }
    }

    pendingDelete?.let { entry ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete memory?", style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    text = entry.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.delete(entry.id)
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
}

@Composable
private fun EmptyMemory(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun MemoryEntryCard(
    entry: MemoryEntry,
    editing: Boolean,
    draft: String,
    onDraft: (String) -> Unit,
    onEdit: () -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            if (editing) {
                StrawberryField(
                    value = draft,
                    onValueChange = onDraft,
                    description = "Edit memory text",
                    label = "Memory entry",
                    singleLine = false,
                    minHeight = true,
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        onClick = onCancel,
                        modifier = Modifier.semantics { contentDescription = "Cancel memory edit" },
                    ) {
                        Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(
                        onClick = onSave,
                        enabled = draft.isNotBlank(),
                        modifier = Modifier.semantics { contentDescription = "Save memory" },
                    ) {
                        Text("Save", color = MaterialTheme.colorScheme.primary)
                    }
                }
            } else {
                Text(
                    text = entry.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${sourceLabel(entry.source)} · ${relativeTime(entry.updatedAt)}",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(
                        onClick = onEdit,
                        modifier = Modifier.semantics {
                            contentDescription = "Edit memory: ${entry.text}"
                        },
                    ) {
                        Text("Edit", color = MaterialTheme.colorScheme.primary)
                    }
                    TextButton(
                        onClick = onDelete,
                        modifier = Modifier.semantics {
                            contentDescription = "Delete memory: ${entry.text}"
                        },
                    ) {
                        Text("Delete", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private fun sourceLabel(source: MemorySource): String = when (source) {
    MemorySource.EXPLICIT -> "Saved explicitly"
    MemorySource.SWEEP -> "Curated by Strawberry"
}
