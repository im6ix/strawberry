package ai.strawberry.ui.theme

import ai.strawberry.ui.theme.ThemeMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontListFontFamily
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the monochrome palette, accent pair, OpenMono family, and bundled font resources. */
class ThemeTest {

    private val scheme = strawberryColorScheme()

    private fun assertColor(expected: Long, actual: Color) {
        val argb = actual.toArgb().toLong() and 0xFFFFFFFFL
        assertEquals("expected #${expected.toString(16)}", expected, argb)
    }

    @Test
    fun `dark monochrome palette is exact`() {
        assertColor(0xFF0E0E0E, scheme.background)
        assertColor(0xFF191919, scheme.surface)
        assertColor(0xFF222222, scheme.surfaceContainerHigh)
        assertColor(0xFFF2F2F2, scheme.onSurface)
        assertColor(0xFF9A9A9A, scheme.onSurfaceVariant)
        assertColor(0xFFDB2033, scheme.primary)
        assertColor(0xFFFFFFFF, scheme.onPrimary)
        assertColor(0xFFA6E3CD, scheme.tertiary)
        assertColor(0xFF2C2C2C, scheme.outlineVariant)
    }

    @Test
    fun `light monochrome palette is exact`() {
        val light = strawberryLightColorScheme()
        assertColor(0xFFF5F5F5, light.background)
        assertColor(0xFFFFFFFF, light.surface)
        assertColor(0xFFEAEAEA, light.surfaceContainerHigh)
        assertColor(0xFF121212, light.onSurface)
        assertColor(0xFF686868, light.onSurfaceVariant)
        assertColor(0xFFDB2033, light.primary)
        assertColor(0xFFFFFFFF, light.onPrimary)
        assertColor(0xFFA6E3CD, light.tertiary)
        assertColor(0xFFDCDCDC, light.outlineVariant)
    }

    @Test
    fun `theme mode resolves against the system setting`() {
        org.junit.Assert.assertFalse(ThemeMode.Light.isDark(systemDark = true))
        org.junit.Assert.assertTrue(ThemeMode.Dark.isDark(systemDark = false))
        org.junit.Assert.assertTrue(ThemeMode.System.isDark(systemDark = true))
        org.junit.Assert.assertFalse(ThemeMode.System.isDark(systemDark = false))
    }

    @Test
    fun `open mono exposes three weights`() {
        assertEquals(3, (openMono as FontListFontFamily).fonts.size)
    }

    @Test
    fun `open mono ttf resources are bundled`() {
        for (name in listOf("openmono_regular", "openmono_medium", "openmono_semibold")) {
            assertTrue("missing res/font/$name.ttf", File("src/main/res/font/$name.ttf").isFile)
        }
    }
}
