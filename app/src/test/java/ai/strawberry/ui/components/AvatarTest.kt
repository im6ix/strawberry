package ai.strawberry.ui.components

import ai.strawberry.store.AgentAvatars
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import android.graphics.Bitmap
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h830dp")
class AvatarTest {

    @get:Rule val compose = createComposeRule()

    @Test
    fun `resolveAvatarColor maps a hex to neutral grey and deterministic fallback otherwise`() {
        assertEquals(Color(0xFF454545), resolveAvatarColor("#123456", "University"))
        assertEquals(Color(0xFF8D8D8D), resolveAvatarColor("#abcdef", "University"))
        val fallback = AgentAvatars.pick("University").color
        assertEquals(resolveAvatarColor(fallback, "University"), resolveAvatarColor("not-a-color", "University"))
        assertEquals(AgentAvatars.pick("Calendar").color, AgentAvatars.pick("Calendar").color)
        assertEquals(
            resolveAvatarColor(AgentAvatars.pick("Calendar").color, "Calendar"),
            resolveAvatarColor(null, "Calendar"),
        )
    }

    @Test
    fun `agent avatar renders emoji with a description or image override`() {
        val app = RuntimeEnvironment.getApplication()
        val photo = File(app.filesDir, "avatar-${System.nanoTime()}.png")
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        photo.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()

        compose.setContent {
            androidx.compose.foundation.layout.Column {
                AgentAvatar(
                    emoji = "🎓",
                    color = "#123456",
                    name = "University",
                    contentDescription = "University avatar",
                    size = 40.dp,
                )
                AgentAvatar(
                    emoji = "🎓",
                    color = "#123456",
                    name = "University",
                    avatarPath = photo.absolutePath,
                    contentDescription = "University photo avatar",
                    size = 40.dp,
                )
            }
        }

        compose.onNodeWithContentDescription("University avatar").assertIsDisplayed()
        compose.onNodeWithContentDescription("University photo avatar").assertIsDisplayed()
        // Emoji appears only for the non-photo avatar.
        compose.onNodeWithText("🎓").assertIsDisplayed()
    }

    @Test
    fun `group avatar renders its label and accepts member emojis`() {
        compose.setContent {
            GroupAvatar(title = "Semester", memberEmojis = listOf("📚", "🗓️"), size = 44.dp)
        }

        compose.onNodeWithContentDescription("Group avatar for Semester: 📚 🗓️").assertIsDisplayed()
    }
}
