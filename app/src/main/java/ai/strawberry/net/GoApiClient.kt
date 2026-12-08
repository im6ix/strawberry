package ai.strawberry.net

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject

open class GoApiClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val sessionId: String = "strawberry",
) {

    // Reasoning models can pause before the first token or between deltas; a read timeout must
    // never turn a live stream into a silent partial answer.
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    /** GET /models, derived from the chat endpoint; the gateway lists every model the key can use. */
    open suspend fun listModels(): List<String> = withContext(Dispatchers.IO) {
        val url = baseUrl.removeSuffix("/chat/completions") + "/models"
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("x-opencode-session", sessionId)
            .get()
            .build()
        client.newCall(request).apply { timeout().timeout(15, TimeUnit.SECONDS) }.execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}: ${serverMessage(r)}")
            val data = JSONObject(r.body?.string().orEmpty()).getJSONArray("data")
            (0 until data.length()).map { data.getJSONObject(it).getString("id") }
        }
    }

    open suspend fun streamChat(req: ChatRequest, onEvent: (StreamEvent) -> Unit): ChatResult {
        val request = Request.Builder()
            .url(baseUrl)
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "text/event-stream")
            // The zen gateway refuses requests without a session id (HTTP 400 MissingSessionID).
            .header("x-opencode-session", sessionId)
            .post(req.toJson().toString().toRequestBody(JSON))
            .build()

        // Stop must free the socket: cancelling the coroutine aborts the HTTP call, so a stalled
        // model stream cannot keep the run suspended after the user aborts it.
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { r ->
                            if (!r.isSuccessful) throw IOException("HTTP ${r.code}: ${serverMessage(r)}")
                            val body = r.body ?: throw IOException("empty response body from $baseUrl")
                            readStream(body.source(), onEvent)
                        }
                    } catch (e: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                        return
                    }
                    if (continuation.isActive) continuation.resume(result)
                }
            })
        }
    }

    /** The server's own explanation for a rejection, e.g. the error.message field of a 400. */
    private fun serverMessage(r: Response): String = runCatching {
        val text = r.body?.string().orEmpty()
        if (text.isEmpty()) return ""
        val o = org.json.JSONObject(text)
        o.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
            ?: o.optString("message").takeIf { it.isNotBlank() }
    }.getOrNull() ?: ""

    private fun readStream(source: BufferedSource, onEvent: (StreamEvent) -> Unit): ChatResult {
        val content = StringBuilder()
        val calls = LinkedHashMap<Int, PartialCall>()
        // A dropped connection keeps the text that already arrived; tool calls are only kept when
        // their arguments are complete JSON, so a half-parsed call never reaches the agent.
        try {
            while (true) {
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.substring(5).trim()
                if (data.isEmpty()) continue
                if (data == "[DONE]") break
                val delta = runCatching { JSONObject(data) }.getOrNull()
                    ?.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                    ?: continue

                (delta.opt("content") as? String)?.takeIf { it.isNotEmpty() }?.let {
                    content.append(it)
                    onEvent(StreamEvent.TextDelta(it))
                }

                val toolCalls = delta.optJSONArray("tool_calls") ?: continue
                for (i in 0 until toolCalls.length()) {
                    val call = toolCalls.optJSONObject(i) ?: continue
                    val index = call.optInt("index", i)
                    val partial = calls[index] ?: PartialCall().also {
                        calls[index] = it
                        onEvent(StreamEvent.ToolCallStart(index))
                    }
                    (call.opt("id") as? String)?.takeIf { it.isNotEmpty() }?.let { partial.id = it }
                    val function = call.optJSONObject("function")
                    (function?.opt("name") as? String)?.takeIf { it.isNotEmpty() }?.let { partial.name = it }
                    (function?.opt("arguments") as? String)?.takeIf { it.isNotEmpty() }?.let {
                        partial.args.append(it)
                        onEvent(StreamEvent.ToolCallArgDelta(index, it))
                    }
                }
            }
        } catch (ignored: IOException) {
            // Review Focus #3: a stream cut mid-arguments ends here, not with an exception.
        }

        val complete = calls.keys.sorted().mapNotNull { index ->
            val partial = calls.getValue(index)
            val args = partial.args.toString().ifBlank { "{}" }
            if (partial.id.isEmpty() || partial.name.isEmpty() ||
                runCatching { JSONObject(args) }.isFailure
            ) {
                null
            } else {
                PendingToolCall(index, partial.id, partial.name, args)
            }
        }
        onEvent(StreamEvent.Finished)
        return ChatResult(content.toString(), complete)
    }

    private fun ChatRequest.toJson(): JSONObject = JSONObject()
        .put("model", model)
        .put("stream", true)
        .put("messages", JSONArray().apply { messages.forEach { put(it.toJson()) } })
        .apply { if (tools.length() > 0) put("tools", tools) }

    private fun ChatMessage.toJson(): JSONObject = JSONObject().apply {
        put("role", role)
        put(
            "content",
            if (images.isEmpty()) {
                content
            } else {
                // OpenAI-compatible multimodal content: the prompt first, then one image per payload.
                JSONArray().apply {
                    put(JSONObject().put("type", "text").put("text", content))
                    images.forEach { b64 ->
                        put(
                            JSONObject()
                                .put("type", "image_url")
                                .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64")),
                        )
                    }
                }
            },
        )
        if (toolCallId != null) put("tool_call_id", toolCallId)
        if (toolCalls.isNotEmpty()) {
            put(
                "tool_calls",
                JSONArray().apply {
                    toolCalls.forEach { call ->
                        put(
                            JSONObject()
                                .put("id", call.id)
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject().put("name", call.name).put("arguments", call.args),
                                ),
                        )
                    }
                },
            )
        }
    }

    private class PartialCall {
        var id = ""
        var name = ""
        val args = StringBuilder()
    }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
