package ai.strawberry.ui.chat

import kotlin.math.abs
import kotlin.math.atan2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TypingDotsGeometryTest {

    @Test
    fun `choreography waves then forms triangle then spins into square and back`() {
        val wave = typingDotsFrame(0.05f)
        assertEquals(3, wave.dots.size)
        assertTrue("wave keeps three dots in a row", wave.dots.zipWithNext().all { (a, b) -> a.x < b.x })
        assertTrue("wave dots are out of phase", wave.dots.map { it.y }.toSet().size == 3)

        val triangle = typingDotsFrame(0.345f)
        assertEquals(3, triangle.dots.size)
        assertEquilateral(triangle.dots)

        val splitting = typingDotsFrame((0.38f + 0.53f) / 2f)
        assertEquals("a fourth dot splits off during the spin", 4, splitting.dots.size)
        assertTrue("split dot grows in", splitting.dots.last().scale in 0.1f..0.9f)

        val square = typingDotsFrame(0.57f)
        assertEquals(4, square.dots.size)
        assertTrue("square dots are fully visible", square.dots.all { it.scale > 0.99f })
        assertSquare(square.dots)

        val merging = typingDotsFrame((0.61f + 0.76f) / 2f)
        assertEquals(4, merging.dots.size)
        assertTrue("extra dot shrinks away", merging.dots.last().scale in 0.1f..0.9f)

        val back = typingDotsFrame(0.95f)
        assertEquals(3, back.dots.size)
        assertTrue("returns to a wave row", back.dots.zipWithNext().all { (a, b) -> a.x < b.x })
        assertEquals(typingDotsFrame(0f), typingDotsFrame(1f))
    }

    @Test
    fun `spin covers the triangle to square and square to triangle transitions`() {
        val splitStart = typingDotsFrame(0.40f)
        val splitEnd = typingDotsFrame(0.52f)
        assertTrue(
            "triangle morph spins",
            angularDistance(angleOf(splitStart.dots.first()), angleOf(splitEnd.dots.first())) > 0.8f,
        )
        assertTrue("fourth dot is mid split", splitEnd.dots.last().scale > 0.5f)

        val mergeStart = typingDotsFrame(0.63f)
        val mergeEnd = typingDotsFrame(0.75f)
        assertTrue(
            "square merge spins",
            angularDistance(angleOf(mergeStart.dots.first()), angleOf(mergeEnd.dots.first())) > 0.8f,
        )
    }

    private fun assertEquilateral(dots: List<TypingDot>) {
        val sides = dots.indices.flatMap { i ->
            ((i + 1) until dots.size).map { j -> distance(dots[i], dots[j]) }
        }
        assertTrue("three distinct points", sides.all { it > 0.1f })
        assertTrue("all triangle sides match", sides.all { abs(it - sides.first()) < 0.02f })
    }

    private fun assertSquare(dots: List<TypingDot>) {
        val centerX = dots.map { it.x }.average().toFloat()
        val centerY = dots.map { it.y }.average().toFloat()
        val radii = dots.map { hypot(it.x - centerX, it.y - centerY) }
        assertTrue("all corners sit on the same circle", radii.all { abs(it - radii.first()) < 0.02f })
        val angles = dots.map { atan2(it.y - centerY, it.x - centerX) }.sorted()
        val gaps = angles.zipWithNext { a, b -> b - a } + (angles.first() + 2 * Math.PI.toFloat() - angles.last())
        assertTrue("corners are evenly quarter-spaced", gaps.all { abs(it - Math.PI.toFloat() / 2f) < 0.05f })
    }

    private fun distance(a: TypingDot, b: TypingDot): Float = hypot(a.x - b.x, a.y - b.y)

    private fun angleOf(dot: TypingDot): Float = atan2(dot.y, dot.x)

    private fun angularDistance(a: Float, b: Float): Float {
        val full = 2f * Math.PI.toFloat()
        val diff = abs(a - b) % full
        return minOf(diff, full - diff)
    }

    private fun hypot(x: Float, y: Float): Float = kotlin.math.sqrt(x * x + y * y)
}
