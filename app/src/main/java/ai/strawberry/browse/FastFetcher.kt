package ai.strawberry.browse

import ai.strawberry.net.DEFAULT_CALL_TIMEOUT_MS
import ai.strawberry.net.awaitCall
import ai.strawberry.net.mobileUserAgent
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer

sealed class FastFetchResult {
    data class Html(val html: String, val status: Int) : FastFetchResult()
    data class Error(val reason: String) : FastFetchResult()
}

class FastFetcher(
    private val client: OkHttpClient = defaultClient(),
    private val callTimeoutMs: Long = DEFAULT_CALL_TIMEOUT_MS,
) {

    suspend fun fetch(url: String): FastFetchResult {
        // Bad URLs fail at Request.Builder; return them as data so no caller sees an exception.
        val request = try {
            Request.Builder().url(url).mobileUserAgent().build()
        } catch (e: IllegalArgumentException) {
            return FastFetchResult.Error("bad url: ${e.message}")
        }

        return client.awaitCall(
            request = request,
            callTimeoutMs = callTimeoutMs,
            onFailure = { e -> FastFetchResult.Error(e.message ?: e.javaClass.simpleName) },
        ) { response ->
            if (!response.isSuccessful) {
                FastFetchResult.Error("HTTP ${response.code}")
            } else {
                try {
                    FastFetchResult.Html(readCapped(response), response.code)
                } catch (e: IOException) {
                    FastFetchResult.Error(e.message ?: "read failed")
                }
            }
        }
    }

    private fun readCapped(response: Response): String {
        val body = response.body ?: return ""
        val source = body.source()
        val buffer = Buffer()
        // read() returns one buffered chunk, so loop until the cap or EOF.
        while (buffer.size < MAX_BODY_BYTES) {
            if (source.read(buffer, MAX_BODY_BYTES - buffer.size) == -1L) break
        }
        return buffer.readString(body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
    }

    private companion object {
        const val MAX_BODY_BYTES = 2L * 1024 * 1024

        fun defaultClient() =
            OkHttpClient.Builder().callTimeout(DEFAULT_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS).build()
    }
}
