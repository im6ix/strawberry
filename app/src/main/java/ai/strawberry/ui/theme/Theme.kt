package ai.strawberry.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** User-selected appearance mode. [Dark] is the historical default. */
enum class ThemeMode { Light, Dark, System }

private val AccentRed = Color(0xFFDB2033)
private val AccentMint = Color(0xFFA6E3CD)

/**
 * Dark monochrome scheme: neutral near-black ground, neutral grey surfaces and ink, with red
 * and mint reserved for small accents. Deliberately fixed — no dynamic color.
 */
fun strawberryColorScheme(): ColorScheme = darkColorScheme(
    primary = AccentRed,
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF2A2A2A),
    onPrimaryContainer = Color(0xFFF2F2F2),
    secondary = Color(0xFF9A9A9A),
    onSecondary = Color(0xFF0E0E0E),
    secondaryContainer = Color(0xFF222222),
    onSecondaryContainer = Color(0xFFF2F2F2),
    tertiary = AccentMint,
    onTertiary = Color(0xFF0E0E0E),
    tertiaryContainer = AccentMint,
    onTertiaryContainer = Color(0xFF0E0E0E),
    error = AccentRed,
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFF222222),
    onErrorContainer = AccentRed,
    background = Color(0xFF0E0E0E),
    onBackground = Color(0xFFF2F2F2),
    surface = Color(0xFF191919),
    onSurface = Color(0xFFF2F2F2),
    surfaceVariant = Color(0xFF222222),
    onSurfaceVariant = Color(0xFF9A9A9A),
    surfaceTint = Color(0xFF191919),
    inverseSurface = Color(0xFFF2F2F2),
    inverseOnSurface = Color(0xFF0E0E0E),
    inversePrimary = AccentRed,
    outline = Color(0xFF3A3A3A),
    outlineVariant = Color(0xFF2C2C2C),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF262626),
    surfaceDim = Color(0xFF090909),
    surfaceContainerLowest = Color(0xFF090909),
    surfaceContainerLow = Color(0xFF131313),
    surfaceContainer = Color(0xFF181818),
    surfaceContainerHigh = Color(0xFF222222),
    surfaceContainerHighest = Color(0xFF2A2A2A),
)

/** Light monochrome: neutral paper and ink with the same two accent colours. */
fun strawberryLightColorScheme(): ColorScheme = lightColorScheme(
    primary = AccentRed,
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFF2F2F2),
    onPrimaryContainer = Color(0xFF121212),
    secondary = Color(0xFF5C5C5C),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE4E4E4),
    onSecondaryContainer = Color(0xFF121212),
    tertiary = AccentMint,
    onTertiary = Color(0xFF111111),
    tertiaryContainer = AccentMint,
    onTertiaryContainer = Color(0xFF111111),
    error = AccentRed,
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF2F2F2),
    onErrorContainer = AccentRed,
    background = Color(0xFFF5F5F5),
    onBackground = Color(0xFF121212),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF121212),
    surfaceVariant = Color(0xFFECECEC),
    onSurfaceVariant = Color(0xFF686868),
    surfaceTint = Color(0xFFFFFFFF),
    inverseSurface = Color(0xFF1A1A1A),
    inverseOnSurface = Color(0xFFF2F2F2),
    inversePrimary = AccentRed,
    outline = Color(0xFFC6C6C6),
    outlineVariant = Color(0xFFDCDCDC),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFFFFFFFF),
    surfaceDim = Color(0xFFE4E4E4),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFAFAFA),
    surfaceContainer = Color(0xFFF2F2F2),
    surfaceContainerHigh = Color(0xFFEAEAEA),
    surfaceContainerHighest = Color(0xFFE0E0E0),
)

fun ThemeMode.isDark(systemDark: Boolean): Boolean = when (this) {
    ThemeMode.Light -> false
    ThemeMode.Dark -> true
    ThemeMode.System -> systemDark
}

/** Applies the monochrome theme and the OpenMono type scale, following [mode]. */
@Composable
fun StrawberryTheme(
    mode: ThemeMode = ThemeMode.Dark,
    content: @Composable () -> Unit,
) {
    val dark = mode.isDark(isSystemInDarkTheme())
    MaterialTheme(
        colorScheme = if (dark) strawberryColorScheme() else strawberryLightColorScheme(),
        typography = StrawberryTypography,
        content = content,
    )
}
