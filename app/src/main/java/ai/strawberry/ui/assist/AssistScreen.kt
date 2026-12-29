package ai.strawberry.ui.assist

import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.ui.common.hostOf
import ai.strawberry.ui.components.ScreenHeader
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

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
        ScreenHeader(
            title = if (manual) "Browser" else "Help needed",
            onBack = onBack,
        ) {
            if (!manual) {
                Box(
                    Modifier
                        .size(8.dp)
                        .clearAndSetSemantics {}
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                )
            }
        }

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
private fun BrowserFooter(onCheckAgain: () -> Unit) {
    Column(Modifier.padding(horizontal = 20.dp)) {
        ActionButton(label = "Check page again", onClick = onCheckAgain, primary = true)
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
        ActionButton(label = "Continue", onClick = onContinue, primary = true)
        Spacer(Modifier.height(10.dp))
        Text(
            text = "Continue is a fallback if completion is not detected.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        ActionButton(label = "Cancel run", onClick = onStop, primary = false)
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun ActionButton(label: String, onClick: () -> Unit, primary: Boolean) {
    var focused by remember { mutableStateOf(false) }
    val shape = if (primary) RoundedCornerShape(16.dp) else RoundedCornerShape(12.dp)
    val height = if (primary) 52.dp else 44.dp
    val accent = MaterialTheme.colorScheme.onSurface
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .clip(shape)
            .then(if (primary) Modifier.background(accent) else Modifier)
            .onFocusChanged { focused = it.isFocused }
            .then(
                when {
                    !focused -> Modifier
                    primary -> Modifier.border(2.dp, MaterialTheme.colorScheme.primary, shape)
                    else -> Modifier.border(1.dp, MaterialTheme.colorScheme.primary, shape)
                },
            )
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = if (primary) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelMedium,
            color = if (primary) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.primary,
        )
    }
}
