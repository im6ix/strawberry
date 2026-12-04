package ai.strawberry.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontListFontFamily
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the Berry & Cream palette, OpenMono family, and bundled font resources. */
class ThemeTest {

    private val scheme = strawberryColorScheme()

    private fun assertColor(expected: Long, actual: Color) {
        val argb = actual.toArgb().toLong() and 0xFFFFFFFFL
        assertEquals("expected #${expected.toString(16)}", expected, argb)
    }

    @Test
    fun `berry and cream palette is exact`() {
        assertColor(0xFF121311, scheme.background)
        assertColor(0xFF1C1E1A, scheme.surface)
        assertColor(0xFF252821, scheme.surfaceContainerHigh)
        assertColor(0xFFF4EBDD, scheme.onSurface)
        assertColor(0xFFB7B0A4, scheme.onSurfaceVariant)
        assertColor(0xFFE56773, scheme.primary)
        assertColor(0xFF211416, scheme.onPrimary)
        assertColor(0xFF9DB89B, scheme.tertiary)
        assertColor(0xFF34372F, scheme.outlineVariant)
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
