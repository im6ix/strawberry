package ai.strawberry.net

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogTest {

    private val chat = ModelInfo("alpha-model", "Alpha Model", 200_000, false)
    private val vision = ModelInfo("vision-model", "Vision Model", 1_000_000, true)

    @After
    fun tearDown() {
        ModelCatalog.clear()
    }

    @Test
    fun `prettify uses the discovered display name`() {
        ModelCatalog.update(listOf(chat))

        assertEquals("Alpha Model", ModelCatalog.prettify("alpha-model"))
    }

    @Test
    fun `prettify title-cases ids not in the catalog`() {
        assertEquals("Made Up Model", ModelCatalog.prettify("made-up-model"))
    }

    @Test
    fun `update preserves gateway order and drops duplicates`() {
        ModelCatalog.update(listOf(chat, vision, chat))

        assertEquals(listOf("alpha-model", "vision-model"), ModelCatalog.available.map { it.id })
        assertEquals("alpha-model", ModelCatalog.defaultId)
    }

    @Test
    fun `metadata lookups come from the discovered model`() {
        ModelCatalog.update(listOf(chat, vision))

        assertEquals(200_000, ModelCatalog.contextWindow("alpha-model"))
        assertFalse(ModelCatalog.visionSupported("alpha-model"))
        assertTrue(ModelCatalog.visionSupported("vision-model"))
    }

    @Test
    fun `unknown models use conservative defaults`() {
        assertEquals(128_000, ModelCatalog.contextWindow("made-up-model"))
        assertFalse(ModelCatalog.visionSupported("made-up-model"))
    }

    @Test
    fun `available flow carries discovered models and clears`() {
        ModelCatalog.update(listOf(chat))
        assertEquals(listOf("alpha-model"), ModelCatalog.availableFlow.value.map { it.id })

        ModelCatalog.clear()
        assertTrue(ModelCatalog.available.isEmpty())
        assertTrue(ModelCatalog.availableFlow.value.isEmpty())
    }
}
