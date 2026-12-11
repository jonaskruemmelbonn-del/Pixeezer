package com.lostf1sh.pixelplayeross.data.network.lyrics

import com.google.gson.JsonParser
import com.lostf1sh.pixelplayeross.di.FastOkHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Minimal client for the public Better Lyrics API (docs.betterlyrics.org).
 *
 * GET /getLyrics?s={title}&a={artist}&al={album}&d={seconds} returns {"ttml": "..."}
 * with word/syllable timings. The docs ask clients to always send all four parameters.
 */
@Singleton
class BetterLyricsClient @Inject constructor(
    @FastOkHttpClient okHttpClient: OkHttpClient
) {
    private val client: OkHttpClient = okHttpClient.newBuilder()
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    /** Returns the raw TTML document, or null if the server has no lyrics for this song. */
    suspend fun fetchTtml(
        title: String,
        artist: String,
        album: String,
        durationSeconds: Int
    ): String? {
        if (title.isBlank() || artist.isBlank()) return null

        for (baseUrl in BASE_URLS) {
            try {
                val url = baseUrl.toHttpUrl().newBuilder()
                    .addPathSegment("getLyrics")
                    .addQueryParameter("s", title)
                    .addQueryParameter("a", artist)
                    .addQueryParameter("al", album)
                    .addQueryParameter("d", durationSeconds.coerceAtLeast(0).toString())
                    .build()
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json")
                    .get()
                    .build()

                client.newCall(request).await().use { response ->
                    if (response.isSuccessful) {
                        // A 200 without a "ttml" field means "no lyrics"; the mirror would say the same.
                        return parseTtmlField(response.body.string())
                    }
                    if (response.code == 404) return null
                    // Any other error: fall through and try the next mirror.
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Network problem or bad response: try the next mirror.
            }
        }
        return null
    }

    private fun parseTtmlField(body: String): String? = try {
        val root = JsonParser.parseString(body)
        if (root.isJsonObject) {
            val field = root.asJsonObject.get("ttml")
            if (field != null && field.isJsonPrimitive) field.asString.takeIf { it.isNotBlank() } else null
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { runCatching { cancel() } }
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                if (continuation.isActive) continuation.resume(response) else response.close()
            }

            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }
        })
    }

    private companion object {
        // lyrics-api.boidu.dev is the documented host; api.betterlyrics.org is its newer mirror.
        val BASE_URLS = listOf("https://lyrics-api.boidu.dev", "https://api.betterlyrics.org")
        const val USER_AGENT = "Pixeezer (https://github.com/MsPerlman/Pixeezer)"
    }
}
