package ai.strawberry.ui.home

import ai.strawberry.store.Agent
import ai.strawberry.store.ChatSummary
import ai.strawberry.ui.common.plainText
import ai.strawberry.ui.common.relativeTime
import ai.strawberry.ui.components.AgentAvatar
import ai.strawberry.ui.components.Avatar
import ai.strawberry.ui.components.CircleIconButton
import ai.strawberry.ui.components.GroupAvatar
import ai.strawberry.ui.components.SectionLabel
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Home: wordmark, new agent/group actions, recent identity cards, account bar. */
@Composable
fun HomeScreen(
    vm: ChatsViewModel,
    onNewChat: () -> Unit,
    onOpenChat: (Long) -> Unit,
    onSettings: () -> Unit,
    onOpenGroup: (Long) -> Unit = {},
    onOpenAgent: (Long) -> Unit = {},
    onManageGroup: (Long) -> Unit = {},
) {
    val summaries by vm.summaries.collectAsState()
    val defaultChat by vm.defaultChat.collectAsState()
    val agents by vm.agents.collectAsState()
    val displayName by vm.displayName.collectAsState()
    var showGroupDialog by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(setOf<Long>()) }

    LaunchedEffect(Unit) { vm.refresh() }

    fun closeGroupDialog() {
        showGroupDialog = false
        selectedIds = emptySet()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 20.dp),
    ) {
        Spacer(Modifier.height(16.dp))
        Text(
            text = "strawberry",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = onNewChat,
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                contentPadding = PaddingValues(horizontal = 16.dp),
                elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp),
            ) {
                Text("+ New agent", style = MaterialTheme.typography.labelLarge)
            }
            OutlinedButton(
                onClick = { showGroupDialog = true },
                modifier = Modifier.semantics { contentDescription = "New group" },
                shape = CircleShape,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                contentPadding = PaddingValues(horizontal = 16.dp),
            ) {
                Text(
                    text = "New group",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        Spacer(Modifier.height(26.dp))
        SectionLabel("RECENT CHATS")
        Spacer(Modifier.height(12.dp))
        val history = summaries.filter { it.id != defaultChat?.id }
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 8.dp),
        ) {
            defaultChat?.let { summary ->
                item(key = "default-${summary.id}") {
                    ChatCard(
                        summary = summary,
                        agents = agents,
                        onOpen = { onOpenChat(summary.id) },
                        onManage = {
                            if (summary.kind.equals("group", ignoreCase = true)) {
                                onManageGroup(summary.id)
                            } else {
                                onOpenAgent(summary.ownerAgentId ?: summary.id)
                            }
                        },
                    )
                }
            }
            items(history, key = { it.id }) { summary ->
                ChatCard(
                    summary = summary,
                    agents = agents,
                    onOpen = { onOpenChat(summary.id) },
                    onManage = {
                        if (summary.kind.equals("group", ignoreCase = true)) {
                            onManageGroup(summary.id)
                        } else {
                            onOpenAgent(summary.ownerAgentId ?: summary.id)
                        }
                    },
                )
            }
            if (defaultChat == null && history.isEmpty()) {
                item {
                    Text(
                        text = "No conversations yet. Tap + New agent to start one.",
                        modifier = Modifier.padding(vertical = 24.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        AccountBar(displayName, onSettings)
        Spacer(Modifier.height(12.dp))
    }

    if (showGroupDialog) {
        AlertDialog(
            onDismissRequest = ::closeGroupDialog,
            title = { Text("New group", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column {
                    Text(
                        "Choose the agents who should be in this group chat.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    agents.forEach { agent ->
                        val checked = agent.id in selectedIds
                        val toggle = {
                            selectedIds = if (checked) selectedIds - agent.id else selectedIds + agent.id
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { toggle() }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = checked, onCheckedChange = { toggle() })
                            Spacer(Modifier.width(6.dp))
                            AgentAvatar(
                                emoji = agent.avatarEmoji,
                                color = agent.avatarColor,
                                name = agent.name,
                                avatarPath = agent.avatarPath,
                                size = 32.dp,
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = agent.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                if (agent.description.isNotBlank()) {
                                    Text(
                                        text = agent.description,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = selectedIds.isNotEmpty(),
                    onClick = {
                        val id = vm.createGroup(selectedIds.toList())
                        closeGroupDialog()
                        if (id != null) onOpenGroup(id)
                    },
                ) { Text("Create group") }
            },
            dismissButton = {
                TextButton(onClick = ::closeGroupDialog) { Text("Cancel") }
            },
            containerColor = MaterialTheme.colorScheme.surface,
        )
    }
}

@Composable
private fun ChatCard(
    summary: ChatSummary,
    agents: List<Agent>,
    onOpen: () -> Unit,
    onManage: () -> Unit,
) {
    val isGroup = summary.kind.equals("group", ignoreCase = true)
    val agentName = summary.agentName?.takeIf { it.isNotBlank() }
    val title = plainText(summary.title).ifBlank {
        if (isGroup) summary.memberNames.joinToString(", ").ifBlank { "Group chat" }
        else agentName ?: "Chat"
    }
    val identity = if (isGroup) {
        val members = summary.memberNames.joinToString(", ")
        if (members.isBlank()) "Group chat" else "Group · $members"
    } else {
        "${agentName ?: "Agent"} · ${if (summary.isMain) "Main chat" else "Direct chat"}"
    }
    val sources = if (summary.sourceCount == 1) "1 source" else "${summary.sourceCount} sources"
    val statusText = if (summary.answered) "Answered" else "No answer yet"
    val memberEmojis = if (isGroup) {
        summary.memberNames.mapNotNull { name -> agents.firstOrNull { it.name == name }?.avatarEmoji }
    } else {
        emptyList()
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable(role = Role.Button, onClick = onOpen)
                    .semantics {
                        contentDescription = "Open chat: $title"
                        role = Role.Button
                    }
                    .padding(start = 16.dp, top = 14.dp, bottom = 14.dp, end = 8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isGroup) {
                        GroupAvatar(
                            title = title,
                            memberEmojis = memberEmojis,
                            size = 44.dp,
                        )
                    } else {
                        AgentAvatar(
                            emoji = summary.agentEmoji.orEmpty(),
                            color = summary.agentColor.orEmpty(),
                            name = agentName ?: title,
                            avatarPath = summary.agentAvatarPath,
                            contentDescription = "${agentName ?: title} avatar",
                            size = 44.dp,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = identity,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = plainText(summary.preview),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(
                                if (summary.answered) {
                                    MaterialTheme.colorScheme.tertiary
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant
                                },
                            ),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "$statusText · $sources · ${relativeTime(summary.updatedAt)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            CircleIconButton(
                glyph = "⋯",
                description = if (isGroup) "Manage group: $title" else "Open agent: ${agentName ?: title}",
                onClick = onManage,
                modifier = Modifier.padding(end = 10.dp),
            )
        }
    }
}

@Composable
private fun AccountBar(displayName: String, onClick: () -> Unit) {
    val name = displayName.ifBlank { "You" }

    Surface(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = "$name, Account & settings"
                role = Role.Button
            },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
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
                    text = "Account & settings",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = "⚙",
                modifier = Modifier.clearAndSetSemantics {},
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
            )
        }
    }
}
