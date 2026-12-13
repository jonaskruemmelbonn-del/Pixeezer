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

/** Zusaetzlicher Anbieter (inoffizielle QQ-Music-Schnittstelle): Song suchen, dann LRC laden. */
@Singleton
class QqMusicLyricsClient @Inject constructor(
    @FastOkHttpClient okHttpClient: OkHttpClient
) {
    private val client: OkHttpClient = okHttpClient.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()

    suspend fun fetchLrc(title: String, artist: String, durationMs: Long): String? = withContext(Dispatchers.IO) {
        if (title.isBlank()) return@withContext null
        val query = listOf(title, artist).filter { it.isNotBlank() }.joinToString(" ")

        val searchUrl = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp".toHttpUrl().newBuilder()
            .addQueryParameter("w", query)
            .addQueryParameter("p", "1")
            .addQueryParameter("n", "10")
            .addQueryParameter("t", "0")
            .addQueryParameter("aggr", "1")
            .addQueryParameter("cr", "1")
            .addQueryParameter("catZhida", "1")
            .addQueryParameter("format", "json")
            .addQueryParameter("inCharset", "utf8")
            .addQueryParameter("outCharset", "utf-8")
            .addQueryParameter("platform", "yqq.json")
            .addQueryParameter("needNewCode", "0")
            .addQueryParameter("g_tk", "5381")
            .addQueryParameter("uin", "0")
            .addQueryParameter("notice", "0")
            .build().toString()
        val list = get(searchUrl)?.let { parseJson(it) }
            ?.getAsJsonObject("data")?.getAsJsonObject("song")?.getAsJsonArray("list") ?: return@withContext null

        val artistLower = artist.lowercase()
        var bestMid: String? = null
        var bestDiff = Long.MAX_VALUE
        for (el in list) {
            val o = el.asJsonObject
            val mid = o.get("songmid")?.asString?.takeIf { it.isNotBlank() } ?: continue
            val seconds = o.get("interval")?.asLong ?: 0L
            val diff = if (durationMs > 0 && seconds > 0) abs(seconds * 1000 - durationMs) else 0L
            if (durationMs > 0 && seconds > 0 && diff > MAX_DIFF_MS) continue
            val singers = o.getAsJsonArray("singer")?.mapNotNull { it.asJsonObject.get("name")?.asString?.lowercase() }.orEmpty()
            if (artistLower.isNotBlank() && singers.isNotEmpty() &&
                singers.none { it.contains(artistLower) || artistLower.contains(it) }
            ) continue
            if (diff < bestDiff) { bestDiff = diff; bestMid = mid }
        }
        val mid = bestMid ?: return@withContext null

        val lyricUrl = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg".toHttpUrl().newBuilder()
            .addQueryParameter("songmid", mid)
            .addQueryParameter("format", "json")
            .addQueryParameter("nobase64", "1")
            .addQueryParameter("g_tk", "5381")
            .addQueryParameter("uin", "0")
            .addQueryParameter("inCharset", "utf8")
            .addQueryParameter("outCharset", "utf-8")
            .addQueryParameter("platform", "yqq.json")
            .addQueryParameter("needNewCode", "0")
            .build().toString()
        val raw = get(lyricUrl)?.let { parseJson(it) }?.get("lyric")?.asString ?: return@withContext null
        val text = if (raw.contains("[")) raw else decodeBase64(raw) ?: return@withContext null
        unescapeEntities(text).takeIf { it.isNotBlank() }
    }

    /** Die Antwort kommt teils als JSONP ("callback({...})"); wir schneiden das JSON heraus. */
    private fun parseJson(body: String): JsonObject? {
        val start = body.indexOf('{')
        val end = body.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JsonParser.parseString(body.substring(start, end + 1)).asJsonObject }.getOrNull()
    }

    private fun decodeBase64(value: String): String? =
        runCatching { String(android.util.Base64.decode(value, android.util.Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()

    private fun unescapeEntities(text: String): String =
        text.replace(Regex("&#(\\d+);")) { m -> m.groupValues[1].toInt().toChar().toString() }
            .replace("&apos;", "'").replace("&quot;", "\"").replace("&amp;", "&")
            .replace("&lt;", "<").replace("&gt;", ">")

    private fun get(url: String): String? {
        val request = Request.Builder().url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
            .header("Referer", "https://y.qq.com/")
            .build()
        return client.newCall(request).execute().use { if (it.isSuccessful) it.body?.string() else null }
    }

    private companion object { const val MAX_DIFF_MS = 5_000L }
}
