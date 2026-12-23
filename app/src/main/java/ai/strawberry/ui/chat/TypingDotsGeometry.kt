package ai.strawberry.ui.chat

import kotlin.math.cos
import kotlin.math.sin

/** One dot of the typing indicator in normalized [-1, 1] coordinates; [scale] drives its radius. */
internal data class TypingDot(val x: Float, val y: Float, val scale: Float = 1f)

internal data class TypingFrame(val dots: List<TypingDot>)

/** Duration of one full wave -> triangle -> square -> wave cycle. */
internal const val TYPING_DOTS_CYCLE_MS = 5_600

// Phase boundaries of the normalized loop (0..1).
private const val WAVE_1_END = 0.17f
private const val TRIANGLE_ALIGN_END = 0.31f
private const val TRIANGLE_HOLD_END = 0.38f
private const val SPLIT_END = 0.53f
private const val SQUARE_HOLD_END = 0.61f
private const val MERGE_END = 0.76f
private const val WAVE_RETURN_END = 0.88f

private val waveX = floatArrayOf(-0.72f, 0f, 0.72f)
private val triangle = listOf(
    0f to -0.86f,
    0.745f to 0.43f,
    -0.745f to 0.43f,
)
// Square corners mapped so the top triangle dot splits into the square's top two corners.
private val square = listOf(
    -0.62f to -0.62f,
    0.62f to 0.62f,
    -0.62f to 0.62f,
    0.62f to -0.62f,
)

private fun normalize(progress: Float): Float = ((progress % 1f) + 1f) % 1f

private fun smooth(u: Float): Float = u * u * (3f - 2f * u)

private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

private fun wavePosition(index: Int, progress: Float): Pair<Float, Float> {
    val y = 0.28f * sin(2f * Math.PI.toFloat() * 3f * progress - index * 1.1f)
    return waveX[index] to y
}

private fun rotationAt(progress: Float): Float = when {
    progress < TRIANGLE_HOLD_END -> 0f
    progress < SPLIT_END -> lerp(0f, 180f, smooth((progress - TRIANGLE_HOLD_END) / (SPLIT_END - TRIANGLE_HOLD_END)))
    progress < SQUARE_HOLD_END ->
        lerp(180f, 200f, (progress - SPLIT_END) / (SQUARE_HOLD_END - SPLIT_END))
    progress < MERGE_END -> lerp(200f, 360f, smooth((progress - SQUARE_HOLD_END) / (MERGE_END - SQUARE_HOLD_END)))
    else -> 0f
}

private fun rotated(x: Float, y: Float, degrees: Float): TypingDot {
    val radians = Math.toRadians(degrees.toDouble())
    val c = cos(radians).toFloat()
    val s = sin(radians).toFloat()
    return TypingDot(x * c - y * s, x * s + y * c)
}

/**
 * Geometry of the typing animation at [progress] (wrapping any real value into one cycle):
 * three dots wave, align into a triangle, spin while a fourth dot splits off into a square,
 * then spin back while the fourth dot merges away and the row resumes.
 */
internal fun typingDotsFrame(progress: Float): TypingFrame {
    val p = normalize(progress)
    val rotation = rotationAt(p)
    return when {
        p < WAVE_1_END || p >= WAVE_RETURN_END -> {
            val dots = List(3) { i ->
                val (x, y) = wavePosition(i, p)
                TypingDot(x, y)
            }
            TypingFrame(dots)
        }

        p < TRIANGLE_ALIGN_END -> {
            val u = smooth((p - WAVE_1_END) / (TRIANGLE_ALIGN_END - WAVE_1_END))
            TypingFrame(List(3) { i ->
                val (wx, wy) = wavePosition(i, p)
                val (tx, ty) = triangle[i]
                rotated(lerp(wx, tx, u), lerp(wy, ty, u), rotation)
            })
        }

        p < TRIANGLE_HOLD_END -> TypingFrame(triangle.map { (x, y) -> rotated(x, y, rotation) })

        p < SPLIT_END -> {
            val u = smooth((p - TRIANGLE_HOLD_END) / (SPLIT_END - TRIANGLE_HOLD_END))
            val dots = List(3) { i ->
                val (tx, ty) = triangle[i]
                val (sx, sy) = square[i]
                rotated(lerp(tx, sx, u), lerp(ty, sy, u), rotation)
            } + rotated(
                lerp(triangle[0].first, square[3].first, u),
                lerp(triangle[0].second, square[3].second, u),
                rotation,
            ).copy(scale = u)
            TypingFrame(dots)
        }

        p < SQUARE_HOLD_END -> TypingFrame(square.map { (x, y) -> rotated(x, y, rotation) })

        p < MERGE_END -> {
            val u = smooth((p - SQUARE_HOLD_END) / (MERGE_END - SQUARE_HOLD_END))
            val dots = List(3) { i ->
                val (tx, ty) = triangle[i]
                val (sx, sy) = square[i]
                rotated(lerp(sx, tx, u), lerp(sy, ty, u), rotation)
            } + rotated(
                lerp(square[3].first, triangle[0].first, u),
                lerp(square[3].second, triangle[0].second, u),
                rotation,
            ).copy(scale = 1f - u)
            TypingFrame(dots)
        }

        else -> {
            val u = smooth((p - MERGE_END) / (WAVE_RETURN_END - MERGE_END))
            TypingFrame(List(3) { i ->
                val (wx, wy) = wavePosition(i, p)
                val (tx, ty) = triangle[i]
                rotated(lerp(tx, wx, u), lerp(ty, wy, u), rotation)
            })
        }
    }
}
