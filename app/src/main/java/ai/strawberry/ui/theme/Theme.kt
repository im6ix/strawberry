package ai.strawberry.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * The single Berry & Cream scheme: warm near-black ground, cream text, strawberry accents.
 * Deliberately fixed — no light variant and no dynamic color.
 */
fun strawberryColorScheme(): ColorScheme = darkColorScheme(
    primary = Color(0xFFE56773),
    onPrimary = Color(0xFF211416),
    tertiary = Color(0xFF9DB89B),
    background = Color(0xFF121311),
    onBackground = Color(0xFFF4EBDD),
    surface = Color(0xFF1C1E1A),
    onSurface = Color(0xFFF4EBDD),
    onSurfaceVariant = Color(0xFFB7B0A4),
    surfaceContainerHigh = Color(0xFF252821),
    outlineVariant = Color(0xFF34372F),
)

/** Applies the fixed Berry & Cream scheme and the OpenMono type scale. */
@Composable
fun StrawberryTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = strawberryColorScheme(),
        typography = StrawberryTypography,
        content = content,
    )
}
