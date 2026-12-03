package ai.strawberry.browse

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer

sealed class FastFetchResult {
    data class Html(val html: String, val status: Int) : FastFetchResult()
    data class Error(val reason: String) : FastFetchResult()
}

class FastFetcher(private val client: OkHttpClient = defaultClient()) {

    suspend fun fetch(url: String): FastFetchResult {
        // Bad URLs fail at Request.Builder; return them as data so no caller sees an exception.
        val request = try {
            Request.Builder().url(url).header("User-Agent", MOBILE_UA).build()
        } catch (e: IllegalArgumentException) {
            return FastFetchResult.Error("bad url: ${e.message}")
        }

        return suspendCoroutine { continuation ->
            client.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resume(FastFetchResult.Error(e.message ?: e.javaClass.simpleName))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        if (!it.isSuccessful) {
                            continuation.resume(FastFetchResult.Error("HTTP ${it.code}"))
                            return
                        }
                        val html = try {
                            readCapped(it)
                        } catch (e: IOException) {
                            continuation.resume(FastFetchResult.Error(e.message ?: "read failed"))
                            return
                        }
                        continuation.resume(FastFetchResult.Html(html, it.code))
                    }
                }
            })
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
        const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Mobile Safari/537.36"

        fun defaultClient() = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()
    }
}
