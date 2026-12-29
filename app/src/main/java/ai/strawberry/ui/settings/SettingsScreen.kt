package ai.strawberry.ui.settings

import ai.strawberry.net.ModelCatalog
import ai.strawberry.ui.components.ScreenHeader
import ai.strawberry.ui.components.SectionLabel
import ai.strawberry.ui.theme.ThemeMode
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private const val MASK = "••••••••••••••••"
private const val APP_VERSION = "0.1.9"
private val SheetEasing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

private sealed interface SettingsSheet {
    data object EditName : SettingsSheet
    data object ApiKey : SettingsSheet
    data object Model : SettingsSheet
    data object ApprovalExpiry : SettingsSheet
    data object ClearHistory : SettingsSheet
    data object Licenses : SettingsSheet
}

private fun hoursLabel(hours: Long): String = if (hours == 1L) "1 hour" else "$hours hours"

/** Settings: profile, agent credentials, appearance, storage and about. */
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
    val themeMode by vm.themeMode.collectAsState()

    var query by remember { mutableStateOf<String?>(null) }
    var sheet by remember { mutableStateOf<SettingsSheet?>(null) }
    var shownSheet by remember { mutableStateOf<SettingsSheet?>(null) }
    var toastText by remember { mutableStateOf("") }
    var toastNonce by remember { mutableIntStateOf(0) }

    fun openSheet(next: SettingsSheet) {
        shownSheet = next
        sheet = next
    }

    fun closeSheet() {
        sheet = null
    }

    fun toast(text: String) {
        toastText = text
        toastNonce++
    }

    LaunchedEffect(Unit) { vm.refresh() }
    LaunchedEffect(toastNonce) {
        if (toastText.isNotBlank()) {
            delay(1700)
            toastText = ""
        }
    }

    BackHandler {
        when {
            sheet != null -> closeSheet()
            query != null -> query = null
            else -> onBack()
        }
    }

    val q = query?.trim().orEmpty()
    fun matches(label: String, vararg keys: String): Boolean {
        if (q.isEmpty()) return true
        return label.contains(q, ignoreCase = true) || keys.any { it.contains(q, ignoreCase = true) }
    }

    val showApiKey = matches("OpenCode Go API key", "api key opencode secret")
    val showModel = matches("Default model", "model")
    val showTheme = matches("Theme", "appearance light dark system")
    val showChat = matches("Chat history", "chat history conversations stored locally")
    val showApproval = matches("Approval expiry", "approval expiry timeout hours")
    val showMemory = matches("Memory", "memory facts rules")
    val showClear = matches("Clear chat history", "clear chat history conversations")
    val showAbout = matches("Strawberry", "about version")
    val showLicenses = matches("Open source licenses", "licenses font open source")
    val anyResults = showApiKey || showModel || showTheme || showChat || showApproval ||
        showMemory || showClear || showAbout || showLicenses

    val clearInteraction = remember { MutableInteractionSource() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            if (query == null) {
                ScreenHeader(
                    title = "SETTINGS",
                    onBack = onBack,
                    titleWeight = FontWeight.SemiBold,
                    trailing = { SearchCircleButton(onClick = { query = "" }) },
                )
            } else {
                SearchHeader(
                    value = query.orEmpty(),
                    onValueChange = { query = it.uppercase() },
                    onClose = { query = null },
                )
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("settings-list"),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
            ) {
                if (q.isEmpty()) {
                    item(key = "profile") {
                        ProfileCard(displayName = displayName, onEdit = { openSheet(SettingsSheet.EditName) })
                        Spacer(Modifier.height(24.dp))
                    }
                }

                if (showApiKey || showModel) {
                    item(key = "agent") {
                        Column {
                            SectionLabel("AGENT")
                            Spacer(Modifier.height(10.dp))
                            SettingsCard {
                                if (showApiKey) {
                                    SettingRow(
                                        label = "OpenCode Go API key",
                                        query = q,
                                        subtitle = if (hasApiKey) MASK else "Not set",
                                        onClick = { openSheet(SettingsSheet.ApiKey) },
                                        description = "OpenCode Go API key",
                                    )
                                }
                                if (showApiKey && showModel) GroupDivider()
                                if (showModel) {
                                    SettingRow(
                                        label = "Default model",
                                        query = q,
                                        value = ModelCatalog.prettify(defaultModelId),
                                        onClick = { openSheet(SettingsSheet.Model) },
                                        description = "Default model: ${ModelCatalog.prettify(defaultModelId)}",
                                    )
                                }
                            }
                            Spacer(Modifier.height(22.dp))
                        }
                    }
                }

                if (showTheme) {
                    item(key = "appearance") {
                        Column {
                            SectionLabel("APPEARANCE")
                            Spacer(Modifier.height(10.dp))
                            AppearanceCard(
                                mode = themeMode,
                                query = q,
                                onSelect = {
                                    vm.setThemeMode(it)
                                    toast("Theme set to ${it.name}")
                                },
                            )
                            Spacer(Modifier.height(22.dp))
                        }
                    }
                }

                if (showChat || showApproval || showMemory || showClear) {
                    item(key = "storage") {
                        Column {
                            SectionLabel("STORAGE & PRIVACY")
                            Spacer(Modifier.height(10.dp))
                            SettingsCard {
                                if (showChat) {
                                    SettingRow(
                                        label = "Chat history",
                                        query = q,
                                        subtitle = "$chatCount ${if (chatCount == 1) "conversation" else "conversations"} · stored locally",
                                        onClick = { openSheet(SettingsSheet.ClearHistory) },
                                        description = "Chat history",
                                    )
                                }
                                if (showChat && (showApproval || showMemory || showClear)) GroupDivider()
                                if (showApproval) {
                                    SettingRow(
                                        label = "Approval expiry",
                                        query = q,
                                        value = hoursLabel(approvalTtlHours),
                                        onClick = { openSheet(SettingsSheet.ApprovalExpiry) },
                                        description = "Approval expiry",
                                    )
                                }
                                if (showApproval && (showMemory || showClear)) GroupDivider()
                                if (showMemory) {
                                    SettingRow(
                                        label = "Memory",
                                        query = q,
                                        subtitle = "Shared facts and each agent's rules",
                                        onClick = onMemory,
                                        description = "Memory",
                                    )
                                }
                                if (showMemory && showClear) GroupDivider()
                                if (showClear) {
                                    SettingRow(
                                        label = "Clear chat history",
                                        query = q,
                                        onClick = { openSheet(SettingsSheet.ClearHistory) },
                                        description = "Clear chat history",
                                        showChevron = false,
                                        danger = true,
                                    )
                                }
                            }
                            Spacer(Modifier.height(22.dp))
                        }
                    }
                }

                if (showAbout || showLicenses) {
                    item(key = "about") {
                        Column {
                            SectionLabel("ABOUT")
                            Spacer(Modifier.height(10.dp))
                            SettingsCard {
                                if (showAbout) {
                                    SettingRow(
                                        label = "Strawberry",
                                        query = q,
                                        value = APP_VERSION,
                                        showChevron = false,
                                    )
                                }
                                if (showAbout && showLicenses) GroupDivider()
                                if (showLicenses) {
                                    SettingRow(
                                        label = "Open source licenses",
                                        query = q,
                                        onClick = { openSheet(SettingsSheet.Licenses) },
                                        description = "Open source licenses",
                                    )
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                        }
                    }
                }

                if (q.isNotEmpty() && !anyResults) {
                    item(key = "no-results") {
                        Text(
                            text = "NO SETTINGS MATCH",
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 30.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = sheet != null,
            modifier = Modifier.fillMaxSize(),
            enter = fadeIn(tween(450)),
            exit = fadeOut(tween(300)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.42f))
                    .clickable(
                        interactionSource = clearInteraction,
                        indication = null,
                        onClick = { closeSheet() },
                    )
                    .semantics { contentDescription = "Close sheet" },
            )
        }

        AnimatedVisibility(
            visible = sheet != null,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(
                initialOffsetY = { it },
                animationSpec = tween(450, easing = SheetEasing),
            ),
            exit = slideOutVertically(
                targetOffsetY = { it },
                animationSpec = tween(300, easing = SheetEasing),
            ),
        ) {
            shownSheet?.let { current ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.navigationBars)
                        .imePadding()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                ) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = SettingsShapes.sheet,
                        color = MaterialTheme.colorScheme.background,
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.CenterHorizontally)
                                    .width(38.dp)
                                    .height(5.dp)
                                    .clip(SettingsShapes.grab)
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            )
                            Spacer(Modifier.height(14.dp))
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 560.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 18.dp)
                                    .padding(bottom = 18.dp),
                            ) {
                                SettingsSheetBody(
                                    sheet = current,
                                    vm = vm,
                                    displayName = displayName,
                                    defaultModelId = defaultModelId,
                                    approvalTtlHours = approvalTtlHours,
                                    onClose = ::closeSheet,
                                    toast = ::toast,
                                )
                            }
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = toastText.isNotBlank(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(bottom = 10.dp, start = 24.dp, end = 24.dp),
            enter = fadeIn(tween(250)) + slideInVertically(
                initialOffsetY = { it / 2 },
                animationSpec = tween(250),
            ),
            exit = fadeOut(tween(250)),
        ) {
            Surface(
                shape = SettingsShapes.toast,
                color = MaterialTheme.colorScheme.onSurface,
            ) {
                Text(
                    text = caps(toastText),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.background,
                )
            }
        }
    }
}

@Composable
private fun SettingsSheetBody(
    sheet: SettingsSheet,
    vm: SettingsViewModel,
    displayName: String,
    defaultModelId: String,
    approvalTtlHours: Long,
    onClose: () -> Unit,
    toast: (String) -> Unit,
) {
    when (sheet) {
        SettingsSheet.EditName -> EditNameSheet(displayName, vm, onClose, toast)
        SettingsSheet.ApiKey -> ApiKeySheet(vm, onClose, toast)
        SettingsSheet.Model -> ModelSheet(defaultModelId, vm, onClose, toast)
        SettingsSheet.ApprovalExpiry -> ApprovalExpirySheet(approvalTtlHours, vm, onClose, toast)
        SettingsSheet.ClearHistory -> ClearHistorySheet(vm, onClose, toast)
        SettingsSheet.Licenses -> LicensesSheet(onClose)
    }
}

@Composable
private fun EditNameSheet(
    displayName: String,
    vm: SettingsViewModel,
    onClose: () -> Unit,
    toast: (String) -> Unit,
) {
    var draft by remember { mutableStateOf(displayName) }
    SheetHeading(title = "Edit profile", subtitle = "This name is shown on this device.")
    SettingsField(
        value = draft,
        onValueChange = { draft = it },
        description = "Display name",
        placeholder = "Your name",
    )
    Spacer(Modifier.height(12.dp))
    PrimaryButton(
        text = "Save",
        onClick = {
            val clean = draft.trim()
            if (clean.isEmpty()) {
                toast("Add a name")
            } else {
                vm.setDisplayName(clean)
                onClose()
                toast("Profile saved")
            }
        },
    )
    GhostButton("Cancel", onClose)
}

@Composable
private fun ApiKeySheet(
    vm: SettingsViewModel,
    onClose: () -> Unit,
    toast: (String) -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    var reveal by remember { mutableStateOf(false) }
    SheetHeading(
        title = "OpenCode Go API key",
        subtitle = "Stored encrypted on this device and used for model requests.",
    )
    SettingsField(
        value = draft,
        onValueChange = { draft = it },
        description = "API key",
        placeholder = "sk-…",
        visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
        trailing = {
            TextButton(
                onClick = { reveal = !reveal },
                contentPadding = PaddingValues(horizontal = 4.dp),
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
        },
    )
    Spacer(Modifier.height(12.dp))
    PrimaryButton(
        text = "Save",
        onClick = {
            val key = draft.trim()
            if (key.isEmpty()) {
                toast("Add an API key")
            } else {
                vm.saveApiKey(key)
                onClose()
                toast("API key saved")
            }
        },
    )
    GhostButton("Cancel", onClose)
}

@Composable
private fun ModelSheet(
    defaultModelId: String,
    vm: SettingsViewModel,
    onClose: () -> Unit,
    toast: (String) -> Unit,
) {
    val models by ModelCatalog.availableFlow.collectAsState()
    SheetHeading(title = "Default model", subtitle = "Used for new conversations.")
    SettingsCard {
        if (models.isEmpty()) {
            Text(
                text = "No models available",
                modifier = Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            models.forEachIndexed { index, model ->
                val selected = model.id == defaultModelId
                SettingRow(
                    label = model.display,
                    onClick = {
                        vm.setDefaultModel(model.id)
                        onClose()
                        toast("Model set to ${model.display}")
                    },
                    showChevron = false,
                    trailing = if (selected) {
                        { CheckMark() }
                    } else {
                        null
                    },
                )
                if (index < models.lastIndex) GroupDivider()
            }
        }
    }
}

@Composable
private fun ApprovalExpirySheet(
    approvalTtlHours: Long,
    vm: SettingsViewModel,
    onClose: () -> Unit,
    toast: (String) -> Unit,
) {
    SheetHeading(
        title = "Approval expiry",
        subtitle = "Unanswered approval cards expire after this long.",
    )
    SettingsCard {
        val options = listOf(1L, 6L, 12L, 24L, 48L, 72L)
        options.forEachIndexed { index, hours ->
            val selected = hours == approvalTtlHours
            SettingRow(
                label = hoursLabel(hours),
                onClick = {
                    vm.setApprovalTtlHours(hours)
                    onClose()
                    toast("Approval expiry set to ${hoursLabel(hours)}")
                },
                showChevron = false,
                trailing = if (selected) {
                    { CheckMark() }
                } else {
                    null
                },
            )
            if (index < options.lastIndex) GroupDivider()
        }
    }
}

@Composable
private fun ClearHistorySheet(
    vm: SettingsViewModel,
    onClose: () -> Unit,
    toast: (String) -> Unit,
) {
    SheetHeading(
        title = "Clear chat history?",
        subtitle = "This removes every conversation and scheduled check stored on this device. Agents and memory stay. This can't be undone.",
    )
    PrimaryButton(
        text = "Clear",
        onClick = {
            vm.clearHistory()
            onClose()
            toast("Chat history cleared")
        },
    )
    GhostButton("Cancel", onClose)
}

@Composable
private fun LicensesSheet(onClose: () -> Unit) {
    SheetHeading(
        title = "Open source licenses",
        subtitle = "OpenMono is bundled under the SIL Open Font License 1.1.",
    )
    PrimaryButton(text = "Close", onClick = onClose)
}

@Composable
private fun SheetHeading(title: String, subtitle: String? = null) {
    Text(
        text = caps(title),
        modifier = Modifier.fillMaxWidth(),
        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = TextAlign.Center,
    )
    if (subtitle != null) {
        Spacer(Modifier.height(6.dp))
        Text(
            text = caps(subtitle),
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
    Spacer(Modifier.height(16.dp))
}

@Composable
private fun CheckMark() {
    Text(
        text = "✓",
        modifier = Modifier.clearAndSetSemantics {},
        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun SearchCircleButton(onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(RoundedCornerShape(13.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(13.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Search settings" },
        contentAlignment = Alignment.Center,
    ) {
        SearchGlyph(size = 18.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SearchHeader(
    value: String,
    onValueChange: (String) -> Unit,
    onClose: () -> Unit,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clip(SettingsShapes.search)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SearchGlyph(size = 18.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester)
                    .semantics { contentDescription = "Search settings" },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) {
                            Text(
                                text = "SEARCH SETTINGS",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        inner()
                    }
                },
            )
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .clickable(role = Role.Button, onClick = onClose)
                    .semantics { contentDescription = "Close search" },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "×",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun SearchGlyph(size: Dp, color: Color) {
    Canvas(Modifier.size(size)) {
        val stroke = 1.8.dp.toPx()
        val radius = this.size.minDimension * 0.28f
        val center = Offset(this.size.width * 0.42f, this.size.height * 0.42f)
        drawCircle(
            color = color,
            radius = radius,
            center = center,
            style = Stroke(width = stroke),
        )
        drawLine(
            color = color,
            start = Offset(this.size.width * 0.64f, this.size.height * 0.64f),
            end = Offset(this.size.width * 0.86f, this.size.height * 0.86f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}
