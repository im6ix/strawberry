package ai.strawberry.agent

import ai.strawberry.browse.ExtractedPage
import java.time.Clock
import org.json.JSONObject

interface Tool {
    val name: String
    /** Non-null when the runtime must check a per-agent capability grant before executing. */
    val capability: Capability? get() = null
    fun schema(): JSONObject

    /**
     * Optional custom approval gate for a capability tool. Returning an explicit [ToolGate]
     * overrides the default capability prompt; returning null uses [PolicyGate.requestFor].
     */
    fun approvalGate(args: JSONObject, ctx: RunContext): ToolGate? = null
    suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult
}

sealed interface ToolGate {
    data class Approval(val request: ApprovalRequest) : ToolGate
    data class Invalid(val message: String) : ToolGate
}

data class ToolResult(val ok: Boolean, val json: JSONObject) {
    companion object {
        fun error(msg: String): ToolResult = ToolResult(false, JSONObject().put("error", msg))
    }
}

data class ScheduleRunContext(val scheduleId: Long, val runId: Long)

/** One user-visible assistant message emitted through the send_message tool. */
data class SentMessage(
    val agentId: Long,
    val content: String,
    /** Set when the runner already persisted this bubble to the chat store. */
    val messageId: Long? = null,
)

data class RunInfo(
    val chatId: Long? = null,
    val modelId: String? = null,
    val scheduleRun: ScheduleRunContext? = null,
    val clock: Clock = Clock.systemDefaultZone(),
    val agentId: Long? = null,
    val threadId: Long? = null,
    val isGroupThread: Boolean = false,
    val delegate: (suspend (String, String) -> ToolResult)? = null,
    val agentName: String = "",
    val delegationDepth: Int = 0,
    val hasGrant: (Capability) -> Boolean = { false },
)

class RunContext(
    val cache: PageCache,
    val emit: (ActivityEvent) -> Unit,
    val info: RunInfo = RunInfo(),
)

class PageCache {
    private val byUrl = LinkedHashMap<String, ExtractedPage>()

    val size: Int get() = byUrl.size

    fun snapshot(): List<ExtractedPage> = byUrl.values.toList()

    fun restore(pages: List<ExtractedPage>) {
        byUrl.clear()
        pages.forEach { page -> byUrl[page.url] = page }
    }

    fun get(url: String): ExtractedPage? = byUrl[url]

    fun getById(pageId: String): ExtractedPage? = byUrl.values.firstOrNull { it.pageId == pageId }

    fun put(page: ExtractedPage): ExtractedPage {
        byUrl[page.url]?.let { return it }
        val stored = page.copy(pageId = "p${byUrl.size + 1}")
        byUrl[page.url] = stored
        return stored
    }

    /**
     * Overwrites the cached page after interact() re-read it. The stable page_id is preserved
     * even when a click navigated to a new URL; the old URL alias is dropped so getById finds
     * the fresh content exactly once.
     */
    fun replace(previous: ExtractedPage, page: ExtractedPage): ExtractedPage {
        val id = get(page.url)?.pageId
            ?: previous.pageId.ifBlank { "p${byUrl.size + 1}" }
        if (previous.url != page.url) byUrl.remove(previous.url)
        val stored = page.copy(pageId = id)
        byUrl[stored.url] = stored
        return stored
    }
}
