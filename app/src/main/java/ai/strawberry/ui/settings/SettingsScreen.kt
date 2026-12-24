package ai.strawberry.ui.settings

import ai.strawberry.ui.components.ScreenHeader
import ai.strawberry.ui.components.SectionLabel
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** Settings: profile, agent credentials/model, fixed appearance, storage, and about. */
@Composable
fun SettingsScreen(
    vm: SettingsViewModel,
    onBack: () -> Unit,
    onMemory: () -> Unit = {},
) {
    val displayName by vm.displayName.collectAsState()
    val defaultModelId by vm.defaultModelId.collectAsState()
    val hasApiKey by vm.hasApiKey.collectAsState()
    val chatCount by vm.chatCount.collectAsState()
    val approvalTtlHours by vm.approvalTtlHours.collectAsState()

    var editName by remember { mutableStateOf(false) }
    var editKey by remember { mutableStateOf(false) }
    var clearHistory by remember { mutableStateOf(false) }
    var showLicenses by remember { mutableStateOf(false) }
    var modelMenu by remember { mutableStateOf(false) }
    var chooseApprovalTtl by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { vm.refresh() }
    BackHandler(onBack = onBack)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        ScreenHeader(title = "Settings", onBack = onBack)

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag("settings-list"),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        ) {
            item {
                ProfileCard(
                    displayName = displayName,
                    editing = editName,
                    onEdit = {
                        editKey = false
                        editName = true
                    },
                    onSave = {
                        vm.setDisplayName(it)
                        editName = false
                    },
                    onCancel = { editName = false },
                )
                Spacer(Modifier.height(28.dp))
            }
            item {
                SectionLabel("AGENT")
                Spacer(Modifier.height(10.dp))
                AgentCard(
                    hasApiKey = hasApiKey,
                    defaultModelId = defaultModelId,
                    modelMenu = modelMenu,
                    editingKey = editKey,
                    onKey = {
                        editName = false
                        editKey = true
                    },
                    onSaveKey = {
                        vm.saveApiKey(it)
                        editKey = false
                    },
                    onCancelKey = { editKey = false },
                    onModelMenu = { modelMenu = it },
                    onModel = {
                        modelMenu = false
                        vm.setDefaultModel(it)
                    },
                )
                Spacer(Modifier.height(26.dp))
            }
            item {
                SectionLabel("APPEARANCE")
                Spacer(Modifier.height(10.dp))
                SettingsCard {
                    MenuRow {
                        Box(
                            Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary),
                        )
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "Berry & Cream",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "Dark theme",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Chevron()
                    }
                }
                Spacer(Modifier.height(26.dp))
            }
            item {
                SectionLabel("STORAGE & PRIVACY")
                Spacer(Modifier.height(10.dp))
                SettingsCard {
                    MenuRow {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "Chat history",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "$chatCount ${if (chatCount == 1) "conversation" else "conversations"} · stored locally",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Chevron()
                    }
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 18.dp),
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                    FocusRow(
                        description = "Approval expiry: ${approvalTtlHours} hours",
                        onClick = { chooseApprovalTtl = true },
                    ) {
                        Text(
                            text = "Approval expiry",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (approvalTtlHours == 1L) "1 hour" else "$approvalTtlHours hours",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(10.dp))
                        Chevron("⌄")
                    }
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 18.dp),
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                    FocusRow(
                        description = "Memory",
                        onClick = onMemory,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "Memory",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "Shared facts and each agent's rules",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Chevron()
                    }
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 18.dp),
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                    FocusRow(
                        description = "Clear chat history",
                        onClick = { clearHistory = true },
                    ) {
                        Text(
                            text = "Clear chat history",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Spacer(Modifier.height(26.dp))
            }
            item {
                SectionLabel("ABOUT")
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Strawberry",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = APP_VERSION,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FocusRow(
                    description = "Open source licenses",
                    onClick = { showLicenses = true },
                    contentPadding = PaddingValues(vertical = 10.dp),
                    background = MaterialTheme.colorScheme.background,
                ) {
                    Text(
                        text = "Open source licenses",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.weight(1f))
                    Chevron()
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    if (clearHistory) {
        AlertDialog(
            onDismissRequest = { clearHistory = false },
            title = { Text("Clear chat history?", style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "This removes every conversation and scheduled check stored on this device. Agents and memory stay. This can't be undone.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.clearHistory()
                    clearHistory = false
                }) {
                    Text("Clear", color = MaterialTheme.colorScheme.primary)
                }
            },
            dismissButton = {
                TextButton(onClick = { clearHistory = false }) {
                    Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            containerColor = MaterialTheme.colorScheme.surface,
        )
    }

    if (chooseApprovalTtl) {
        AlertDialog(
            onDismissRequest = { chooseApprovalTtl = false },
            title = { Text("Approval expiry", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column {
                    Text(
                        "Unanswered approval cards expire after this long.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    listOf(1L, 6L, 12L, 24L, 48L, 72L).forEach { hours ->
                        TextButton(
                            onClick = {
                                vm.setApprovalTtlHours(hours)
                                chooseApprovalTtl = false
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = if (hours == 1L) "1 hour" else "$hours hours",
                                color = if (hours == approvalTtlHours) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { chooseApprovalTtl = false }) {
                    Text("Close", color = MaterialTheme.colorScheme.primary)
                }
            },
            containerColor = MaterialTheme.colorScheme.surface,
        )
    }

    if (showLicenses) {
        AlertDialog(
            onDismissRequest = { showLicenses = false },
            title = { Text("Open source licenses", style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "OpenMono is bundled under the SIL Open Font License 1.1.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(onClick = { showLicenses = false }) {
                    Text("Close", color = MaterialTheme.colorScheme.primary)
                }
            },
            containerColor = MaterialTheme.colorScheme.surface,
        )
    }
}

private const val APP_VERSION = "0.1.9"
