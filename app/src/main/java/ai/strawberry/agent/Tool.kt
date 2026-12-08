package ai.strawberry.agent

import ai.strawberry.browse.ExtractedPage
import org.json.JSONObject

interface Tool {
    val name: String
    fun schema(): JSONObject
    suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult
}

data class ToolResult(val ok: Boolean, val json: JSONObject) {
    companion object {
        fun error(msg: String): ToolResult = ToolResult(false, JSONObject().put("error", msg))
    }
}

class RunContext(val cache: PageCache, val emit: (ActivityEvent) -> Unit)

class PageCache {
    private val byUrl = LinkedHashMap<String, ExtractedPage>()

    val size: Int get() = byUrl.size

    fun get(url: String): ExtractedPage? = byUrl[url]

    fun getById(pageId: String): ExtractedPage? = byUrl.values.firstOrNull { it.pageId == pageId }

    fun put(page: ExtractedPage): ExtractedPage {
        byUrl[page.url]?.let { return it }
        val stored = page.copy(pageId = "p${byUrl.size + 1}")
        byUrl[page.url] = stored
        return stored
    }

    /** Overwrites the cached text after interact() re-read the same page. */
    fun replace(page: ExtractedPage): ExtractedPage {
        val stored = page.copy(pageId = get(page.url)?.pageId ?: page.pageId)
        byUrl[stored.url] = stored
        return stored
    }
}
