package ai.strawberry.ui.assist

import ai.strawberry.browse.AndroidWebViewEngine
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

@Composable
internal fun BrowserChrome(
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

