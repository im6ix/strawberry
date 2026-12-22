package ai.strawberry.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray

data class ModelInfo(
    val id: String,
    val display: String,
    val context: Int,
    val vision: Boolean,
)

/**
 * Models discovered from the gateway `/models` metadata. Nothing about a model is hardcoded:
 * display name, context window, and image support all come straight from the response.
 */
object ModelCatalog {

    private const val DEFAULT_CONTEXT = 128_000

    /** Parses `/models` data and keeps the models Strawberry can use for tool-calling chat. */
    internal fun parse(data: JSONArray): List<ModelInfo> =
        (0 until data.length()).mapNotNull { i ->
            val model = data.optJSONObject(i) ?: return@mapNotNull null
            val id = model.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (model.optString("type", "chat") != "chat") return@mapNotNull null
            val tools = model.optJSONObject("capabilities")
                ?.optJSONObject("tools")
                ?.optBoolean("supported", true) ?: true
            if (!tools) return@mapNotNull null

            val inputs = model.optJSONObject("modalities")?.optJSONArray("input")
            val vision = inputs != null &&
                (0 until inputs.length()).any { inputs.optString(it).startsWith("image/") }
            val context = model.optJSONObject("limit")
                ?.optInt("context", 0)
                ?.takeIf { it > 0 } ?: DEFAULT_CONTEXT

            ModelInfo(
                id = id,
                display = model.optString("name").takeIf { it.isNotBlank() } ?: prettify(id),
                context = context,
                vision = vision,
            )
        }.distinctBy { it.id }

    private val _available = MutableStateFlow<List<ModelInfo>>(emptyList())
    val available: List<ModelInfo> get() = _available.value
    val availableFlow: StateFlow<List<ModelInfo>> = _available.asStateFlow()

    /** First model the gateway lists; used until the user saves an explicit default. */
    val defaultId: String get() = available.firstOrNull()?.id.orEmpty()

    fun update(models: List<ModelInfo>) {
        _available.value = models.distinctBy { it.id }
    }

    fun clear() {
        _available.value = emptyList()
    }

    fun find(id: String): ModelInfo? = available.firstOrNull { it.id == id }

    fun contextWindow(id: String): Int = find(id)?.context ?: DEFAULT_CONTEXT

    /** Driven by the gateway's `modalities.input` metadata; unknown models stay conservative. */
    fun visionSupported(id: String): Boolean = find(id)?.vision ?: false

    fun prettify(id: String): String = find(id)?.display ?: id.split('-').joinToString(" ") { w ->
        if (w.isEmpty()) w else w[0].uppercase() + w.substring(1)
    }
}
