package ai.strawberry.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogTest {

    @Test
    fun `prettify uses the curated display name`() {
        assertEquals("DeepSeek V4.1 Flash", ModelCatalog.prettify("deepseek-v4.1-flash"))
    }

    @Test
    fun `prettify title-cases unknown ids`() {
        assertEquals("Made Up Model", ModelCatalog.prettify("made-up-model"))
    }

    @Test
    fun `sorted puts favorites first then id`() {
        val ids = ModelCatalog.sorted(ModelCatalog.FALLBACK).map { it.id }

        assertEquals(ModelCatalog.FALLBACK.distinct().size, ids.size)
        assertEquals(
            listOf(
                "deepseek-v4.1-flash", "deepseek-v4-pro", "glm-5.3", "kimi-k3",
                "minimax-m3", "qwen3.8-flash", "grok-4.6", "gpt-5.6-luna",
                "deepseek-v4-flash", "glm-5.1", "glm-5.2", "hy3",
                "kimi-k2.7-code", "longcat-2.0", "mimo-v2.5",
            ),
            ids,
        )
    }

    @Test
    fun `sorted fills display context and vision`() {
        val info = ModelCatalog.sorted(listOf("deepseek-v4-pro")).single()

        assertEquals("DeepSeek V4 Pro", info.display)
        assertEquals(1_000_000, info.context)
        assertFalse(info.vision)
    }

    @Test
    fun `context window defaults for unknown ids`() {
        assertEquals(1_000_000, ModelCatalog.contextWindow("deepseek-v4-pro"))
        assertEquals(128_000, ModelCatalog.contextWindow("made-up-model"))
    }

    @Test
    fun `vision heuristic`() {
        assertTrue(ModelCatalog.visionSupported("gpt-5.6-luna"))
        assertTrue(ModelCatalog.visionSupported("deepseek-v4-flash-vision-exp"))
        assertFalse(ModelCatalog.visionSupported("deepseek-v4-flash"))
    }

    @Test
    fun `available uses discovered models and falls back when empty`() {
        try {
            ModelCatalog.update(listOf("made-up-model"))
            assertEquals(listOf("made-up-model"), ModelCatalog.available.map { it.id })

            ModelCatalog.update(emptyList())
            assertEquals(
                ModelCatalog.sorted(ModelCatalog.FALLBACK).map { it.id },
                ModelCatalog.available.map { it.id },
            )
        } finally {
            ModelCatalog.update(emptyList())
        }
    }
}
