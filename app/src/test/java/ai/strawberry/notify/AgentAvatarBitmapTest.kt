package ai.strawberry.notify

import ai.strawberry.store.Agent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AgentAvatarBitmapTest {

    private val agent = Agent(
        id = 1L,
        name = "Ava",
        description = "",
        instructions = "",
        avatarEmoji = "",
        avatarColor = "#D95D6E",
    )

    @Test
    fun `fallback avatar draws tinted circle and letter`() {
        val bitmap = agentAvatarBitmap(agent, 64)

        assertEquals(64, bitmap.width)
        assertEquals(64, bitmap.height)
        assertEquals(0, Color.alpha(bitmap.getPixel(0, 0)))
        assertEquals(Color.parseColor("#D95D6E"), bitmap.getPixel(12, 32))
        val glyphPixels = (16 until 48).sumOf { x ->
            (8 until 56).count { y ->
                val pixel = bitmap.getPixel(x, y)
                Color.alpha(pixel) > 0 && pixel != Color.parseColor("#D95D6E")
            }
        }
        assertTrue(glyphPixels > 0)
    }

    @Test
    fun `photo avatar is center cropped and scaled`() {
        val app = RuntimeEnvironment.getApplication()
        val source = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply { color = Color.RED }
        val canvas = Canvas(source)
        canvas.drawRect(0f, 0f, 40f, 40f, paint)
        paint.color = Color.BLUE
        canvas.drawRect(40f, 0f, 80f, 40f, paint)
        val file = File(app.cacheDir, "avatar-test.png")
        FileOutputStream(file).use { source.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val withPhoto = agent.copy(avatarPath = file.absolutePath)

        val bitmap = agentAvatarBitmap(withPhoto, 64)

        assertEquals(64, bitmap.width)
        assertEquals(64, bitmap.height)
        assertEquals(Color.RED, bitmap.getPixel(10, 32))
        assertEquals(Color.BLUE, bitmap.getPixel(54, 32))
    }
}
