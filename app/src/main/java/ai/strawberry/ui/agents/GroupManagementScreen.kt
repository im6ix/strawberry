package ai.strawberry.ui.agents

import ai.strawberry.store.Agent
import ai.strawberry.ui.components.AgentAvatar
import ai.strawberry.ui.components.ScreenHeader
import ai.strawberry.ui.components.SectionLabel
import ai.strawberry.ui.components.StrawberryField
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Group management: title editing plus adding and removing member agents. */
@Composable
fun GroupManagementScreen(
    vm: GroupManagementViewModel,
    onBack: () -> Unit,
) {
    val state by vm.state.collectAsState()
    var titleDraft by remember { mutableStateOf(state.title) }
    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { vm.refresh() }
    LaunchedEffect(state.title) { titleDraft = state.title }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        ScreenHeader(title = "Group", onBack = onBack)
        if (state.missing) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "This group no longer exists.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Column
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag("group-management-list"),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        ) {
            item {
                SectionLabel("GROUP TITLE")
                Spacer(Modifier.height(8.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.padding(16.dp)) {
                        StrawberryField(
                            value = titleDraft,
                            onValueChange = { titleDraft = it },
                            description = "Group title",
                            placeholder = "Group title",
                        )
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(
                                onClick = { vm.updateTitle(titleDraft) },
                                modifier = Modifier.semantics {
                                    contentDescription = "Save group title"
                                },
                            ) {
                                Text("Save title", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(20.dp))
            }

            item {
                SectionLabel("MEMBERS")
                Spacer(Modifier.height(8.dp))
                if (!state.canRemoveMember && state.members.isNotEmpty()) {
                    Text(
                        text = "A group needs at least one member.",
                        modifier = Modifier.padding(bottom = 8.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(state.members, key = { "member-${it.id}" }) { agent ->
                MemberRow(
                    agent = agent,
                    actionLabel = "Remove",
                    actionDescription = "Remove ${agent.name}",
                    enabled = state.canRemoveMember,
                    onAction = { vm.removeMember(agent.id) },
                )
                Spacer(Modifier.height(10.dp))
            }

            item {
                Spacer(Modifier.height(10.dp))
                SectionLabel("ADD AGENTS")
                Spacer(Modifier.height(8.dp))
                if (state.availableAgents.isEmpty()) {
                    Text(
                        text = "All agents are already in this group.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(state.availableAgents, key = { "available-${it.id}" }) { agent ->
                MemberRow(
                    agent = agent,
                    actionLabel = "Add",
                    actionDescription = "Add ${agent.name}",
                    enabled = true,
                    onAction = { vm.addMember(agent.id) },
                    highlightAction = true,
                )
                Spacer(Modifier.height(10.dp))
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
}

@Composable
private fun MemberRow(
    agent: Agent,
    actionLabel: String,
    actionDescription: String,
    enabled: Boolean,
    onAction: () -> Unit,
    highlightAction: Boolean = false,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AgentAvatar(
                emoji = agent.avatarEmoji,
                color = agent.avatarColor,
                name = agent.name,
                avatarPath = agent.avatarPath,
                size = 40.dp,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = agent.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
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
            TextButton(
                onClick = onAction,
                enabled = enabled,
                modifier = Modifier.semantics { contentDescription = actionDescription },
            ) {
                Text(
                    text = actionLabel,
                    color = when {
                        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                        highlightAction -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}
