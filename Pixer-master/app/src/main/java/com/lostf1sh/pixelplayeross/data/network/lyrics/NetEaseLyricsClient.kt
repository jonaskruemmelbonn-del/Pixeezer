package com.lostf1sh.pixelplayeross.data.network.lyrics

import com.google.gson.JsonParser
import com.lostf1sh.pixelplayeross.di.FastOkHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * Zusaetzlicher Anbieter fuer zeilengenaue Songtexte (inoffizielle oeffentliche NetEase-Schnittstelle).
 * Sucht den Song, nimmt nur Treffer mit passender Laenge und liefert den rohen LRC-Text.
 */
@Singleton
class NetEaseLyricsClient @Inject constructor(
    @FastOkHttpClient okHttpClient: OkHttpClient
) {
    private val client: OkHttpClient = okHttpClient.newBuilder()
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun fetchLrc(title: String, artist: String, durationMs: Long): String? = withContext(Dispatchers.IO) {
        if (title.isBlank()) return@withContext null
        val query = listOf(title, artist).filter { it.isNotBlank() }.joinToString(" ")

        val searchUrl = "https://music.163.com/api/search/get/web".toHttpUrl().newBuilder()
            .addQueryParameter("csrf_token", "")
            .addQueryParameter("s", query)
            .addQueryParameter("type", "1")
            .addQueryParameter("offset", "0")
            .addQueryParameter("total", "true")
            .addQueryParameter("limit", "10")
            .build()
        val searchBody = get(searchUrl.toString()) ?: return@withContext null
        val songs = JsonParser.parseString(searchBody).asJsonObject
            .getAsJsonObject("result")?.getAsJsonArray("songs") ?: return@withContext null

        val artistLower = artist.lowercase()
        var bestId: Long? = null
        var bestScore = Long.MAX_VALUE
        for (el in songs) {
            val obj = el.asJsonObject
            val id = obj.get("id")?.asLong ?: continue
            val duration = obj.get("duration")?.asLong ?: obj.get("dt")?.asLong ?: 0L
            val diff = if (durationMs > 0 && duration > 0) abs(duration - durationMs) else 0L
            if (durationMs > 0 && duration > 0 && diff > MAX_DURATION_DIFF_MS) continue
            val artistNames = obj.getAsJsonArray("artists")
                ?.mapNotNull { it.asJsonObject.get("name")?.asString?.lowercase() }.orEmpty()
            val artistMatches = artistLower.isBlank() || artistNames.any { it.contains(artistLower) || artistLower.contains(it) }
            if (!artistMatches) continue
            if (diff < bestScore) {
                bestScore = diff
                bestId = id
            }
        }
        val id = bestId ?: return@withContext null

        val lyricBody = get("https://music.163.com/api/song/lyric?id=$id&lv=1&kv=1&tv=-1") ?: return@withContext null
        JsonParser.parseString(lyricBody).asJsonObject
            .getAsJsonObject("lrc")?.get("lyric")?.asString
            ?.takeIf { it.isNotBlank() }
    }

    private fun get(url: String): String? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
            .header("Referer", "https://music.163.com/")
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null else response.body?.string()
        }
    }

    private companion object {
        const val MAX_DURATION_DIFF_MS = 5_000L
    }
}
