package ai.strawberry.ui.theme

import ai.strawberry.R
import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight

/** Bundled OpenMono weights: Regular for body, Medium for titles, SemiBold for headings and buttons. */
val openMono = FontFamily(
    Font(R.font.openmono_regular, FontWeight.Normal),
    Font(R.font.openmono_medium, FontWeight.Medium),
    Font(R.font.openmono_semibold, FontWeight.SemiBold),
)

private fun TextStyle.mono(weight: FontWeight): TextStyle =
    copy(fontFamily = openMono, fontWeight = weight)

/** Material 3 type scale with OpenMono in every slot. */
val StrawberryTypography: Typography = Typography().let { base ->
    Typography(
        displayLarge = base.displayLarge.mono(FontWeight.SemiBold),
        displayMedium = base.displayMedium.mono(FontWeight.SemiBold),
        displaySmall = base.displaySmall.mono(FontWeight.SemiBold),
        headlineLarge = base.headlineLarge.mono(FontWeight.SemiBold),
        headlineMedium = base.headlineMedium.mono(FontWeight.SemiBold),
        headlineSmall = base.headlineSmall.mono(FontWeight.SemiBold),
        titleLarge = base.titleLarge.mono(FontWeight.SemiBold),
        titleMedium = base.titleMedium.mono(FontWeight.Medium),
        titleSmall = base.titleSmall.mono(FontWeight.Medium),
        bodyLarge = base.bodyLarge.mono(FontWeight.Normal),
        bodyMedium = base.bodyMedium.mono(FontWeight.Normal),
        bodySmall = base.bodySmall.mono(FontWeight.Normal),
        labelLarge = base.labelLarge.mono(FontWeight.SemiBold),
        labelMedium = base.labelMedium.mono(FontWeight.SemiBold),
        labelSmall = base.labelSmall.mono(FontWeight.SemiBold),
    )
}
