package ai.strawberry.net

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal const val DEFAULT_CALL_TIMEOUT_MS = 15_000L

internal const val MOBILE_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/131.0.0.0 Mobile Safari/537.36"

/** First-party page and search traffic presents as the phone's mobile Chromium. */
internal fun Request.Builder.mobileUserAgent(): Request.Builder =
    header("User-Agent", MOBILE_USER_AGENT)

/**
 * Enqueue [request] as one cancellable suspend call with a per-call cap. Production shares an
 * OkHttpClient across clients, so the cap belongs on the call; a stricter client cap still wins.
 */
internal suspend fun <T> OkHttpClient.awaitCall(
    request: Request,
    callTimeoutMs: Long,
    onFailure: (IOException) -> T,
    onResponse: (Response) -> T,
): T = suspendCancellableCoroutine { continuation ->
    val call = newCall(request)
    val clientCap = callTimeoutMillis.toLong()
    val effectiveMs = if (clientCap > 0) minOf(clientCap, callTimeoutMs) else callTimeoutMs
    call.timeout().timeout(effectiveMs, TimeUnit.MILLISECONDS)
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resume(onFailure(e))
        }

        override fun onResponse(call: Call, response: Response) {
            val result = response.use(onResponse)
            if (continuation.isActive) continuation.resume(result)
        }
    })
}
