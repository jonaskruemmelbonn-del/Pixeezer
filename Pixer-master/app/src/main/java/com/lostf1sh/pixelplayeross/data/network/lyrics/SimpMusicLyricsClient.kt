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

/**
 * Community-Datenbank von SimpMusic (api-lyrics.simpmusic.org). Das Antwortformat ist nicht offiziell
 * dokumentiert, deshalb liest der Parser mehrere moegliche Feldnamen und gibt bei Abweichung einfach null zurueck.
 */
@Singleton
class SimpMusicLyricsClient @Inject constructor(
    @FastOkHttpClient okHttpClient: OkHttpClient
) {
    private val client: OkHttpClient = okHttpClient.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()

    suspend fun fetchLrc(title: String, artist: String, durationMs: Long): String? = withContext(Dispatchers.IO) {
        if (title.isBlank()) return@withContext null
        val query = listOf(title, artist).filter { it.isNotBlank() }.joinToString(" ")
        val url = "https://api-lyrics.simpmusic.org/v1/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .build().toString()
        val root = get(url)?.let { runCatching { JsonParser.parseString(it) }.getOrNull() } ?: return@withContext null
        val items = extractItems(root)

        val artistLower = artist.lowercase()
        var best: String? = null
        var bestDiff = Long.MAX_VALUE
        for (o in items) {
            val synced = o.firstString("syncedLyrics", "syncedLyric", "synced_lyrics") ?: continue
            val seconds = o.firstLong("durationSeconds", "duration", "durationSec") ?: 0L
            val diff = if (durationMs > 0 && seconds > 0) abs(seconds * 1000 - durationMs) else 0L
            if (durationMs > 0 && seconds > 0 && diff > MAX_DIFF_MS) continue
            val itemArtist = o.firstString("artistName", "artist")?.lowercase().orEmpty()
            if (artistLower.isNotBlank() && itemArtist.isNotBlank() &&
                !(itemArtist.contains(artistLower) || artistLower.contains(itemArtist))
            ) continue
            if (diff < bestDiff) { bestDiff = diff; best = synced }
        }
        best?.takeIf { it.contains("[") }
    }

    private fun extractItems(root: JsonElement): List<JsonObject> {
        val array = when {
            root.isJsonArray -> root.asJsonArray
            root.isJsonObject -> root.asJsonObject.get("data")?.let {
                if (it.isJsonArray) it.asJsonArray else null
            }
            else -> null
        } ?: return emptyList()
        return array.filter { it.isJsonObject }.map { it.asJsonObject }
    }

    private fun JsonObject.firstString(vararg names: String): String? =
        names.firstNotNullOfOrNull { n -> get(n)?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } }

    private fun JsonObject.firstLong(vararg names: String): Long? =
        names.firstNotNullOfOrNull { n -> get(n)?.takeIf { it.isJsonPrimitive }?.asString?.toDoubleOrNull()?.toLong() }

    private fun get(url: String): String? {
        val request = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36").build()
        return client.newCall(request).execute().use { if (it.isSuccessful) it.body?.string() else null }
    }

    private companion object { const val MAX_DIFF_MS = 5_000L }
}
