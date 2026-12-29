package ai.strawberry.notify

import ai.strawberry.store.Agent
import ai.strawberry.store.AgentAvatars
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.File

private val HEX_COLOR = Regex("#[0-9A-Fa-f]{6}")

internal fun agentAvatarBitmap(agent: Agent, sizePx: Int = 128): Bitmap {
    val size = sizePx.coerceAtLeast(1)
    val photo = agent.avatarPath
        ?.takeIf { it.isNotBlank() && File(it).isFile }
        ?.let { path -> runCatching { BitmapFactory.decodeFile(path) }.getOrNull() }
    if (photo != null) {
        val side = minOf(photo.width, photo.height)
        val square = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(square)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val left = (photo.width - side) / 2
        val top = (photo.height - side) / 2
        canvas.drawBitmap(
            photo,
            Rect(left, top, left + side, top + side),
            Rect(0, 0, size, size),
            paint,
        )
        photo.recycle()
        return square
    }

    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val colorHex = agent.avatarColor.trim().takeIf { HEX_COLOR.matches(it) }
        ?: AgentAvatars.pick(agent.name).color
    paint.color = AgentAvatars.monochromeArgb(colorHex)
    canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
    val glyph = agent.avatarEmoji.ifBlank { agent.name.trim().take(1).uppercase().ifBlank { "?" } }
    paint.color = Color.WHITE
    paint.textAlign = Paint.Align.CENTER
    paint.textSize = size * 0.55f
    val metrics = paint.fontMetrics
    canvas.drawText(glyph, size / 2f, size / 2f - (metrics.ascent + metrics.descent) / 2f, paint)
    return bitmap
}
