package ai.strawberry.agent

import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import java.time.Instant
import java.time.ZoneOffset
import org.json.JSONArray
import org.json.JSONObject

/** Deterministic text-only recall tools scoped to threads the calling agent owns or belongs to. */
object RecallTools {
    const val SEARCH = "search_history"
    const val LIST = "list_threads"
    const val OPEN = "open_thread"

    fun all(store: ChatStore, agents: AgentStore): List<Tool> = listOf(
        SearchHistoryTool(store),
        ListThreadsTool(store, agents),
        OpenThreadTool(store, agents),
    )
}

class SearchHistoryTool(private val store: ChatStore) : Tool {
    override val name = RecallTools.SEARCH

    override fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put(
                    "description",
                    "Search your own accessible past thread messages and summaries with short keywords. " +
                        "Use this whenever the user refers to an earlier conversation not in the current context.",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put(
                                "query",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Short keyword query, e.g. quiz or exam dates"),
                            ),
                        )
                        .put("required", JSONArray().put("query")),
                ),
        )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        val agentId = ctx.info.agentId ?: return ToolResult.error("recall is not available in this run")
        val query = args.optString("query").trim()
        if (query.isEmpty()) return ToolResult.error("query is required")
        val boundedQuery = ContextBudget.clipChars(query, MAX_QUERY_CHARS)
        val hits = store.searchHistory(agentId, boundedQuery, MAX_HITS)
        val results = JSONArray()
        hits.forEach { hit ->
            results.put(
                JSONObject()
                    .put("thread_id", hit.threadId)
                    .put("title", ContextBudget.clipChars(hit.threadTitle, MAX_TITLE_CHARS))
                    .put("date", isoDate(hit.updatedAt))
                    .put("source", hit.source)
                    .put("snippet", ContextBudget.clipChars(hit.snippet, MAX_SNIPPET_CHARS)),
            )
        }
        return ToolResult(
            true,
            JSONObject()
                .put("query", boundedQuery)
                .put("results", results),
        )
    }

    private companion object {
        const val MAX_HITS = 5
        const val MAX_QUERY_CHARS = 200
        const val MAX_TITLE_CHARS = 100
        const val MAX_SNIPPET_CHARS = 180
    }
}

class ListThreadsTool(
    private val store: ChatStore,
    private val agents: AgentStore,
) : Tool {
    override val name = RecallTools.LIST

    override fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put(
                    "description",
                    "List your accessible threads newest-active first with title, date, and a short " +
                        "summary snippet. Use it when a history search finds nothing.",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put("properties", JSONObject()),
                ),
        )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        val agentId = ctx.info.agentId ?: return ToolResult.error("recall is not available in this run")
        val accessible = store.threadsForAgent(agentId)
        val listed = accessible.take(MAX_THREADS)
        val threads = JSONArray()
        listed.forEach { thread ->
            val snippet = thread.summary?.trim().orEmpty().ifEmpty {
                latestPreview(thread.id)
            }
            threads.put(
                JSONObject()
                    .put("thread_id", thread.id)
                    .put("title", ContextBudget.clipChars(thread.title.trim().ifBlank { "Untitled thread" }, MAX_TITLE_CHARS))
                    .put("date", isoDate(thread.updatedAt))
                    .put("kind", thread.kind.name.lowercase())
                    .put("summary_snippet", ContextBudget.clipChars(snippet, MAX_SNIPPET_CHARS)),
            )
        }
        return ToolResult(
            true,
            JSONObject()
                .put("threads", threads)
                .put("truncated", accessible.size > listed.size),
        )
    }

    private fun latestPreview(threadId: Long): String {
        val row = store.messages(threadId).lastOrNull { it.role == "user" || it.role == "assistant" }
            ?: return ""
        return TranscriptRenderer.contentWithImagePlaceholder(row)
    }

    private companion object {
        const val MAX_THREADS = 25
        const val MAX_TITLE_CHARS = 120
        const val MAX_SNIPPET_CHARS = 200
    }
}

class OpenThreadTool(
    private val store: ChatStore,
    private val agents: AgentStore,
) : Tool {
    override val name = RecallTools.OPEN

    override fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put(
                    "description",
                    "Open one of your accessible threads by id and return its title, summary, and a " +
                        "capped window of recent messages.",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put(
                                "thread_id",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "Thread id from search_history or list_threads"),
                            ),
                        )
                        .put("required", JSONArray().put("thread_id")),
                ),
        )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        val agentId = ctx.info.agentId ?: return ToolResult.error("recall is not available in this run")
        val rawId = if (args.has("thread_id")) {
            args.opt("thread_id")?.toString()?.toLongOrNull()
        } else {
            null
        } ?: return ToolResult.error("thread_id is required")
        val thread = store.accessibleThread(rawId, agentId)
            ?: return ToolResult.error("thread not found or not accessible")
        val names = agents.list().associate { it.id to it.name }
        val rows = store.messageRows(thread.id)
        val selectedNewestFirst = mutableListOf<JSONObject>()
        var usedTokens = 0
        var truncated = false
        for (row in rows.asReversed()) {
            val message = row.message
            val speaker = when (message.role) {
                "user" -> "User"
                "assistant" -> TranscriptRenderer.speakerName(names, message.senderAgentId)
                "system" -> "System"
                else -> message.role
            }
            val content = ContextBudget.clipChars(
                TranscriptRenderer.contentWithImagePlaceholder(message),
                MAX_MESSAGE_CHARS,
            )
            val tokens = ContextBudget.estimateTextTokens("$speaker: $content") + 6
            if (selectedNewestFirst.isNotEmpty() &&
                usedTokens + tokens > OPEN_THREAD_TOKEN_BUDGET
            ) {
                truncated = true
                break
            }
            selectedNewestFirst += JSONObject()
                .put("message_id", row.id)
                .put("speaker", speaker)
                .put("role", message.role)
                .put("content", content)
            usedTokens += tokens
            if (usedTokens >= OPEN_THREAD_TOKEN_BUDGET) {
                if (rows.size > selectedNewestFirst.size) truncated = true
                break
            }
        }
        val messages = JSONArray()
        selectedNewestFirst.asReversed().forEach { messages.put(it) }
        val result = JSONObject()
            .put("thread_id", thread.id)
            .put("title", ContextBudget.clipChars(thread.title.trim().ifBlank { "Untitled thread" }, MAX_TITLE_CHARS))
            .put("date", isoDate(thread.updatedAt))
            .put("messages", messages)
            .put("truncated", truncated)
        val summary = thread.summary?.trim().orEmpty()
        if (summary.isNotEmpty()) {
            result.put("summary", ContextBudget.clipChars(summary, MAX_SUMMARY_CHARS))
        } else {
            result.put("summary", JSONObject.NULL)
        }
        return ToolResult(true, result)
    }

    private companion object {
        const val OPEN_THREAD_TOKEN_BUDGET = 1_200
        const val MAX_MESSAGE_CHARS = 1_400
        const val MAX_SUMMARY_CHARS = 1_500
        const val MAX_TITLE_CHARS = 120
    }
}

private fun isoDate(epochMillis: Long): String =
    Instant.ofEpochMilli(epochMillis).atZone(ZoneOffset.UTC).toLocalDate().toString()
