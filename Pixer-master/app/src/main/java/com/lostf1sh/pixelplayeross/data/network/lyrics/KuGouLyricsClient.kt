package com.lostf1sh.pixelplayeross.data.network.lyrics

import com.google.gson.JsonElement
import com.google.gson.JsonObject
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

/** Zusaetzlicher Anbieter (inoffizielle KuGou-Schnittstelle): Song suchen, dann LRC laden. */
@Singleton
class KuGouLyricsClient @Inject constructor(
    @FastOkHttpClient okHttpClient: OkHttpClient
) {
    private val client: OkHttpClient = okHttpClient.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()

    suspend fun fetchLrc(title: String, artist: String, durationMs: Long): String? = withContext(Dispatchers.IO) {
        if (title.isBlank()) return@withContext null
        val query = listOf(title, artist).filter { it.isNotBlank() }.joinToString(" ")

        val searchUrl = "https://mobilecdn.kugou.com/api/v3/search/song".toHttpUrl().newBuilder()
            .addQueryParameter("format", "json")
            .addQueryParameter("showtype", "1")
            .addQueryParameter("page", "1")
            .addQueryParameter("pagesize", "10")
            .addQueryParameter("keyword", query)
            .build().toString()
        val infos = get(searchUrl)?.let { JsonParser.parseString(it).asJsonObject }
            ?.getAsJsonObject("data")?.getAsJsonArray("info") ?: return@withContext null

        val artistLower = artist.lowercase()
        var bestHash: String? = null
        var bestDiff = Long.MAX_VALUE
        for (el in infos) {
            val o = el.asJsonObject
            val hash = o.str("hash") ?: continue
            val seconds = o.get("duration")?.asLong ?: 0L
            val diff = if (durationMs > 0 && seconds > 0) abs(seconds * 1000 - durationMs) else 0L
            if (durationMs > 0 && seconds > 0 && diff > MAX_DIFF_MS) continue
            val singer = o.str("singername")?.lowercase().orEmpty()
            if (artistLower.isNotBlank() && singer.isNotBlank() && !(singer.contains(artistLower) || artistLower.contains(singer))) continue
            if (diff < bestDiff) { bestDiff = diff; bestHash = hash }
        }
        val hash = bestHash ?: return@withContext null

        val lyricSearch = "https://lyrics.kugou.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("ver", "1")
            .addQueryParameter("man", "yes")
            .addQueryParameter("client", "pc")
            .addQueryParameter("keyword", query)
            .addQueryParameter("duration", durationMs.coerceAtLeast(0).toString())
            .addQueryParameter("hash", hash)
            .build().toString()
        val candidate = get(lyricSearch)?.let { JsonParser.parseString(it).asJsonObject }
            ?.getAsJsonArray("candidates")?.firstOrNull()?.asJsonObject ?: return@withContext null
        val id = candidate.str("id") ?: return@withContext null
        val accessKey = candidate.str("accesskey") ?: return@withContext null

        val downloadUrl = "https://lyrics.kugou.com/download".toHttpUrl().newBuilder()
            .addQueryParameter("ver", "1")
            .addQueryParameter("client", "pc")
            .addQueryParameter("id", id)
            .addQueryParameter("accesskey", accessKey)
            .addQueryParameter("fmt", "lrc")
            .addQueryParameter("charset", "utf8")
            .build().toString()
        val content = get(downloadUrl)?.let { JsonParser.parseString(it).asJsonObject }?.str("content")
            ?: return@withContext null
        val text = if (content.contains("[")) content else decodeBase64(content)
        text?.removePrefix("\uFEFF")?.takeIf { it.isNotBlank() }
    }

    private fun JsonObject.str(name: String): String? =
        get(name)?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }

    private fun decodeBase64(value: String): String? =
        runCatching { String(android.util.Base64.decode(value, android.util.Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()

    private fun get(url: String): String? {
        val request = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36").build()
        return client.newCall(request).execute().use { if (it.isSuccessful) it.body?.string() else null }
    }

    private companion object { const val MAX_DIFF_MS = 5_000L }
}
