package ai.strawberry.agent

import ai.strawberry.browse.ExtractedPage
import ai.strawberry.browse.LinkRef
import ai.strawberry.net.ChatMessage
import ai.strawberry.net.PendingToolCall
import ai.strawberry.store.AgentStore
import ai.strawberry.store.Approval
import ai.strawberry.store.ChatStore
import ai.strawberry.store.ThreadKind
import org.json.JSONArray
import org.json.JSONObject

/** Background schedule context carried through a parked chain for later continuation delivery. */
data class BackgroundCheckpoint(
    val scheduleId: Long,
    val scheduleRunId: Long,
    val revision: Int,
    val mode: String,
)

/** Everything needed to resume a parked turn chain at arbitrary delegation depth. */
data class ChainCheckpoint(
    val threadId: Long,
    val targetIds: List<Long>,
    val targetIndex: Int,
    val answers: List<TurnAnswer>,
    val messages: List<SentMessage> = emptyList(),
    val turnCounter: Int,
    val visitedSignatures: Set<String>,
    val prompt: String,
    val promptMessageId: Long?,
    val attachmentPath: String?,
    val attachmentMime: String?,
    val rootImages: List<String>,
    val frames: List<LoopSnapshot>,
    val background: BackgroundCheckpoint? = null,
    val watermarkMessageId: Long? = null,
    val version: Int = 1,
)


/**
 * A parked checkpoint may only resume while its thread, agents, and access relationships still
 * exist. Direct threads allow any existing teammate as a delegated participant; group threads
 * require every participant to still be a member.
 */
fun ChainCheckpoint.canResume(
    chatStore: ChatStore,
    agents: AgentStore,
    approval: Approval,
): Boolean {
    if (threadId != approval.threadId) return false
    val thread = chatStore.thread(threadId) ?: return false
    if (frames.isEmpty() || targetIds.isEmpty()) return false
    val frameAgentIds = frames.map { frame -> frame.agentId ?: return false }
    val referenced = (frameAgentIds + targetIds + approval.requestingAgentId).distinct()
    if (referenced.any { agents.get(it) == null }) return false
    return when (thread.kind) {
        ThreadKind.DIRECT ->
            thread.ownerAgentId != null && targetIds.contains(thread.ownerAgentId)
        ThreadKind.GROUP ->
            referenced.all { chatStore.isMember(threadId, it) }
    }
}

/** JSON codec so parked chains survive process death without keeping coroutines alive. */
object ChainCheckpointCodec {

    fun encode(checkpoint: ChainCheckpoint): String = JSONObject()
        .put("version", checkpoint.version)
        .put("threadId", checkpoint.threadId)
        .put("targetIds", JSONArray(checkpoint.targetIds))
        .put("targetIndex", checkpoint.targetIndex)
        .put(
            "answers",
            JSONArray().apply {
                checkpoint.answers.forEach { answer ->
                    put(
                        JSONObject()
                            .put("agentId", answer.agentId)
                            .put("agentName", answer.agentName)
                            .put("content", answer.content)
                            .put("messages", sentMessagesToJson(answer.messages)),
                    )
                }
            },
        )
        .put("messages", sentMessagesToJson(checkpoint.messages))
        .put("turnCounter", checkpoint.turnCounter)
        .put("visitedSignatures", JSONArray(checkpoint.visitedSignatures.toList()))
        .put("prompt", checkpoint.prompt)
        .putNullableLong("promptMessageId", checkpoint.promptMessageId)
        .putNullable("attachmentPath", checkpoint.attachmentPath)
        .putNullable("attachmentMime", checkpoint.attachmentMime)
        .put("rootImages", JSONArray(checkpoint.rootImages))
        .put("frames", JSONArray().apply { checkpoint.frames.forEach { put(loopToJson(it)) } })
        .putNullableLong("watermarkMessageId", checkpoint.watermarkMessageId)
        .apply {
            checkpoint.background?.let { background ->
                put(
                    "background",
                    JSONObject()
                        .put("scheduleId", background.scheduleId)
                        .put("scheduleRunId", background.scheduleRunId)
                        .put("revision", background.revision)
                        .put("mode", background.mode),
                )
            }
        }
        .toString()

    fun decode(payload: String): ChainCheckpoint? = try {
        val root = JSONObject(payload)
        val targetIds = root.optJSONArray("targetIds")
        val frames = root.optJSONArray("frames")
        if (targetIds == null || frames == null) return null
        val answersArray = root.optJSONArray("answers")
        val answers = buildList {
            if (answersArray != null) {
                for (i in 0 until answersArray.length()) {
                    val item = answersArray.optJSONObject(i) ?: continue
                    add(
                        TurnAnswer(
                            agentId = item.optLong("agentId"),
                            agentName = item.optString("agentName"),
                            content = item.optString("content"),
                            messages = sentMessagesFromJson(item.optJSONArray("messages")),
                        ),
                    )
                }
            }
        }
        val visited = buildSet {
            val array = root.optJSONArray("visitedSignatures") ?: return@buildSet
            for (i in 0 until array.length()) {
                array.optString(i).takeIf { it.isNotEmpty() }?.let { add(it) }
            }
        }
        val images = buildList {
            val array = root.optJSONArray("rootImages") ?: return@buildList
            for (i in 0 until array.length()) add(array.optString(i))
        }
        val loopFrames = buildList {
            for (i in 0 until frames.length()) {
                val item = frames.optJSONObject(i) ?: continue
                add(loopFromJson(item))
            }
        }
        val background = root.optJSONObject("background")?.let { item ->
            BackgroundCheckpoint(
                scheduleId = item.optLong("scheduleId"),
                scheduleRunId = item.optLong("scheduleRunId"),
                revision = item.optInt("revision"),
                mode = item.optString("mode"),
            )
        }
        ChainCheckpoint(
            threadId = root.getLong("threadId"),
            targetIds = buildList {
                for (i in 0 until targetIds.length()) add(targetIds.getLong(i))
            },
            targetIndex = root.optInt("targetIndex"),
            answers = answers,
            messages = sentMessagesFromJson(root.optJSONArray("messages")),
            turnCounter = root.optInt("turnCounter"),
            visitedSignatures = visited,
            prompt = root.optString("prompt"),
            promptMessageId = root.nullableLong("promptMessageId"),
            attachmentPath = root.nullableString("attachmentPath"),
            attachmentMime = root.nullableString("attachmentMime"),
            rootImages = images,
            frames = loopFrames,
            background = background,
            watermarkMessageId = root.nullableLong("watermarkMessageId"),
            version = root.optInt("version", 1),
        )
    } catch (_: Exception) {
        null
    }

    private fun loopToJson(snapshot: LoopSnapshot): JSONObject = JSONObject()
        .putNullableLong("agentId", snapshot.agentId)
        .put("depth", snapshot.depth)
        .put("model", snapshot.model)
        .put("system", messageToJson(snapshot.system))
        .put("history", JSONArray().apply { snapshot.history.forEach { put(messageToJson(it)) } })
        .put("turn", messageToJson(snapshot.turn))
        .put("inRun", JSONArray().apply { snapshot.inRun.forEach { put(messageToJson(it)) } })
        .put("baseToolsJson", snapshot.baseToolsJson)
        .put("promptToolsJson", snapshot.promptToolsJson)
        .put("executed", snapshot.executed)
        .put("lastText", snapshot.lastText)
        .put("messages", sentMessagesToJson(snapshot.messages))
        .put(
            "pendingCalls",
            JSONArray().apply { snapshot.pendingCalls.forEach { put(toolCallToJson(it)) } },
        )
        .put(
            "cachePages",
            JSONArray().apply { snapshot.cachePages.forEach { put(pageToJson(it)) } },
        )

    private fun loopFromJson(json: JSONObject): LoopSnapshot = LoopSnapshot(
        agentId = json.nullableLong("agentId"),
        depth = json.optInt("depth"),
        model = json.optString("model"),
        system = messageFromJson(json.getJSONObject("system")),
        history = messagesFromJson(json.optJSONArray("history")),
        turn = messageFromJson(json.getJSONObject("turn")),
        inRun = messagesFromJson(json.optJSONArray("inRun")),
        baseToolsJson = json.optString("baseToolsJson", "[]"),
        promptToolsJson = json.optString("promptToolsJson", "[]"),
        executed = json.optInt("executed"),
        lastText = json.optString("lastText"),
        pendingCalls = toolCallsFromJson(json.optJSONArray("pendingCalls")),
        cachePages = pagesFromJson(json.optJSONArray("cachePages")),
        messages = sentMessagesFromJson(json.optJSONArray("messages")),
    )

    private fun sentMessagesToJson(messages: List<SentMessage>): JSONArray = JSONArray().apply {
        messages.forEach { message ->
            put(
                JSONObject()
                    .put("agentId", message.agentId)
                    .put("content", message.content)
                    .putNullableLong("messageId", message.messageId),
            )
        }
    }

    private fun sentMessagesFromJson(array: JSONArray?): List<SentMessage> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                add(
                    SentMessage(
                        agentId = item.optLong("agentId"),
                        content = item.optString("content"),
                        messageId = item.nullableLong("messageId"),
                    ),
                )
            }
        }
    }

    private fun messageToJson(message: ChatMessage): JSONObject = JSONObject()
        .put("role", message.role)
        .put("content", message.content)
        .putNullable("toolCallId", message.toolCallId)
        .put(
            "toolCalls",
            JSONArray().apply { message.toolCalls.forEach { put(toolCallToJson(it)) } },
        )
        .put("images", JSONArray(message.images))

    private fun messageFromJson(json: JSONObject): ChatMessage = ChatMessage(
        role = json.optString("role"),
        content = json.optString("content"),
        toolCallId = json.nullableString("toolCallId"),
        toolCalls = toolCallsFromJson(json.optJSONArray("toolCalls")),
        images = buildList {
            val images = json.optJSONArray("images") ?: return@buildList
            for (i in 0 until images.length()) add(images.optString(i))
        },
    )

    private fun messagesFromJson(array: JSONArray?): List<ChatMessage> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { add(messageFromJson(it)) }
            }
        }
    }

    private fun toolCallToJson(call: PendingToolCall): JSONObject = JSONObject()
        .put("index", call.index)
        .put("id", call.id)
        .put("name", call.name)
        .put("args", call.args)

    private fun toolCallsFromJson(array: JSONArray?): List<PendingToolCall> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                add(
                    PendingToolCall(
                        index = item.optInt("index"),
                        id = item.optString("id"),
                        name = item.optString("name"),
                        args = item.optString("args"),
                    ),
                )
            }
        }
    }

    private fun pageToJson(page: ExtractedPage): JSONObject = JSONObject()
        .put("pageId", page.pageId)
        .put("url", page.url)
        .put("title", page.title)
        .put("text", page.text)
        .put(
            "links",
            JSONArray().apply {
                page.links.forEach { link ->
                    put(JSONObject().put("text", link.text).put("url", link.url))
                }
            },
        )

    private fun pagesFromJson(array: JSONArray?): List<ExtractedPage> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val links = buildList {
                    val array = item.optJSONArray("links") ?: return@buildList
                    for (j in 0 until array.length()) {
                        val link = array.optJSONObject(j) ?: continue
                        add(LinkRef(link.optString("text"), link.optString("url")))
                    }
                }
                add(
                    ExtractedPage(
                        pageId = item.optString("pageId"),
                        url = item.optString("url"),
                        title = item.optString("title"),
                        text = item.optString("text"),
                        links = links,
                    ),
                )
            }
        }
    }

    private fun JSONObject.putNullable(key: String, value: String?): JSONObject {
        if (value == null) put(key, JSONObject.NULL) else put(key, value)
        return this
    }

    private fun JSONObject.putNullableLong(key: String, value: Long?): JSONObject {
        if (value == null) put(key, JSONObject.NULL) else put(key, value)
        return this
    }

    private fun JSONObject.nullableString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key)
    }

    private fun JSONObject.nullableLong(key: String): Long? {
        if (!has(key) || isNull(key)) return null
        return optLong(key)
    }
}
