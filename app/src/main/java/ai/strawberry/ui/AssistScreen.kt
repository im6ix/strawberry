package ai.strawberry.ui

import ai.strawberry.browse.AndroidWebViewEngine
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * Assist hand-off: the engine's real shared WebView under a custom browser chrome while the human
 * clears the site's check. The coordinator owns completion detection; Continue retries the
 * existing visible load, Cancel aborts the run.
 *
 * With [manual] the same chrome becomes a plain in-app browser the user opened themselves
 * (feed row tap) to log in or clear a check — nothing is paused, the run keeps going, and the
 * shared cookie jar carries the session to every later agent fetch.
 */
@Composable
fun AssistScreen(
    engine: AndroidWebViewEngine,
    onStop: () -> Unit,
    onBack: () -> Unit,
    url: String = "",
    onContinue: () -> Unit = {},
    manual: Boolean = false,
    loadOnOpen: Boolean = true,
    onCheckAgain: (String) -> Unit = {},
) {
    BackHandler(onBack = onBack)

    if (manual && loadOnOpen && url.isNotBlank()) {
        // The engine's WebView must be driven on the main thread; composition effects run there.
        LaunchedEffect(url) { engine.webView().loadUrl(url) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        AssistHeader(onBack = onBack, manual = manual)

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 20.dp),
        ) {
            if (!manual) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "One quick check",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "The site needs to verify you're human.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "Strawberry will wait until you finish.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(18.dp))
            }
            BrowserChrome(
                engine = engine,
                address = hostOf(url),
                manual = manual,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        }

        if (!manual) {
            AssistFooter(onContinue = onContinue, onStop = onStop)
        } else {
            BrowserFooter(
                onCheckAgain = {
                    onCheckAgain(engine.webView().url ?: url)
                },
            )
        }
    }
}

@Composable
private fun AssistHeader(onBack: () -> Unit, manual: Boolean) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .padding(horizontal = 16.dp),
    ) {
        CircleIconButton(
            glyph = "‹",
            description = "Back",
            onClick = onBack,
            modifier = Modifier.align(Alignment.CenterStart),
        )
        Text(
            text = if (manual) "Browser" else "Help needed",
            modifier = Modifier.align(Alignment.Center),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (!manual) {
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .size(8.dp)
                    .clearAndSetSemantics {}
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
            )
        }
    }
}

@Composable
private fun BrowserChrome(
    engine: AndroidWebViewEngine,
    address: String,
    modifier: Modifier = Modifier,
    manual: Boolean = false,
) {
    Surface(
        modifier = modifier.testTag("assist-chrome"),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChromeGlyph("‹", "Browser back") { engine.webView().goBack() }
                Spacer(Modifier.width(8.dp))
                ChromeGlyph("›", "Browser forward") { engine.webView().goForward() }
                Spacer(Modifier.width(8.dp))
                if (manual) {
                    AddressField(engine, address, Modifier.weight(1f))
                } else {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(16.dp))
                            .background(MaterialTheme.colorScheme.background)
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(9.dp)
                                .clearAndSetSemantics {}
                                .border(
                                    1.dp,
                                    MaterialTheme.colorScheme.onSurfaceVariant,
                                    RoundedCornerShape(2.dp),
                                ),
                        )
                        Spacer(Modifier.width(7.dp))
                        Text(
                            text = address,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "↻",
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable { engine.webView().reload() }
                                .semantics { contentDescription = "Reload page" }
                                .padding(4.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                    }
                }
            }
            AndroidView(
                factory = { engine.hostWebView() },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .testTag("assist-webview"),
            )
        }
    }
}

/** Editable address bar for the manual browser tab: type or paste a URL, Go loads it. */
@Composable
private fun AddressField(engine: AndroidWebViewEngine, address: String, modifier: Modifier = Modifier) {
    var text by remember { mutableStateOf("") }
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            value = text,
            onValueChange = { text = it },
            modifier = Modifier
                .weight(1f)
                .semantics { contentDescription = "Address" },
            textStyle = MaterialTheme.typography.labelSmall.copy(
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
            singleLine = true,
            cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurfaceVariant),
            decorationBox = { inner ->
                if (text.isEmpty()) {
                    Row {
                        Text(
                            text = address.ifBlank { "type a url" },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        )
                    }
                }
                inner()
            },
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = "Go",
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .clickable {
                    val typed = text.trim()
                    if (typed.isEmpty()) return@clickable
                    val target = if (typed.startsWith("http://") || typed.startsWith("https://")) typed
                    else "https://$typed"
                    engine.webView().loadUrl(target)
                }
                .semantics { contentDescription = "Go" }
                .padding(horizontal = 10.dp, vertical = 5.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun BrowserFooter(onCheckAgain: () -> Unit) {
    Column(Modifier.padding(horizontal = 20.dp)) {
        PrimaryAction(label = "Check page again", onClick = onCheckAgain)
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Signed in or finished? Let Strawberry re-check this page now.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun AssistFooter(onContinue: () -> Unit, onStop: () -> Unit) {
    Column(Modifier.padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "Agent paused",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = "waiting for you",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(12.dp))
        PrimaryAction(label = "Continue", onClick = onContinue)
        Spacer(Modifier.height(10.dp))
        Text(
            text = "Continue is a fallback if completion is not detected.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        QuietAction(label = "Cancel run", onClick = onStop)
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun PrimaryAction(label: String, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(shape)
            .background(MaterialTheme.colorScheme.primary)
            .onFocusChanged { focused = it.isFocused }
            .then(if (focused) Modifier.border(2.dp, MaterialTheme.colorScheme.onPrimary, shape) else Modifier)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onPrimary,
        )
    }
}

@Composable
private fun QuietAction(label: String, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(shape)
            .onFocusChanged { focused = it.isFocused }
            .then(if (focused) Modifier.border(1.dp, MaterialTheme.colorScheme.primary, shape) else Modifier)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun ChromeGlyph(glyph: String, description: String, onClick: () -> Unit) {
    Text(
        text = glyph,
        modifier = Modifier
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = 6.dp, vertical = 4.dp),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

