package com.lostf1sh.pixelplayeross.data.network.lyrics

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lostf1sh.pixelplayeross.data.model.Lyrics
import com.lostf1sh.pixelplayeross.data.model.SyncedLine
import com.lostf1sh.pixelplayeross.data.model.SyncedWord
import com.lostf1sh.pixelplayeross.di.FastOkHttpClient
import com.lostf1sh.pixelplayeross.utils.LyricsUtils
import com.lostf1sh.pixelplayeross.utils.TtmlLyricsParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/** Gemeinsame Hilfen: HTTP-Abfrage, JSON-Zugriff und das Zuordnen eines Treffers zum gesuchten Song. */
internal object LyricsClientSupport {
    private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"

    fun http(base: OkHttpClient): OkHttpClient = base.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()

    fun get(client: OkHttpClient, url: String): String? {
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).header("Accept", "application/json,text/plain,*/*").build()
        return client.newCall(request).execute().use { if (it.isSuccessful) it.body?.string()?.takeIf { s -> s.isNotBlank() } else null }
    }

    fun json(text: String?): JsonElement? = text?.let { runCatching { JsonParser.parseString(it) }.getOrNull() }

    fun JsonObject.str(vararg names: String): String? =
        names.firstNotNullOfOrNull { n -> get(n)?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } }

    fun JsonObject.num(vararg names: String): Long? =
        names.firstNotNullOfOrNull { n -> get(n)?.takeIf { it.isJsonPrimitive }?.asString?.toDoubleOrNull()?.toLong() }

    private fun norm(s: String): String =
        s.lowercase().replace(Regex("[\\(\\[].*?[\\)\\]]"), " ").replace(Regex("[^\\p{L}\\p{N}]+"), "")

    /** Kleinere Zahl = besserer Treffer, null = passt nicht. Dauer in Sekunden (0 = unbekannt). */
    fun matchScore(reqTitle: String, reqArtist: String, reqDurationSec: Int, title: String?, artist: String?, durationSec: Int?): Int? {
        val rt = norm(reqTitle)
        val t = norm(title.orEmpty())
        if (rt.isEmpty() || t.isEmpty()) return null
        val titleOk = rt == t || rt.contains(t) || t.contains(rt)
        if (!titleOk) return null
        val ra = norm(reqArtist)
        val a = norm(artist.orEmpty())
        if (ra.isNotEmpty() && a.isNotEmpty() && !(ra.contains(a) || a.contains(ra))) return null
        var score = if (rt == t) 0 else 10
        if (reqDurationSec > 0 && durationSec != null && durationSec > 0) {
            val diff = abs(reqDurationSec - durationSec)
            if (diff > 6) return null
            score += diff
        }
        return score
    }
}

/** LyricsPlus (lyricsplus.binimum.org): oft mit Wort-/Silbenzeiten. */
@Singleton
class LyricsPlusClient @Inject constructor(@FastOkHttpClient okHttpClient: OkHttpClient) {
    private val client = LyricsClientSupport.http(okHttpClient)

    suspend fun fetch(title: String, artist: String, album: String?, durationSec: Int): Lyrics? = withContext(Dispatchers.IO) {
        if (title.isBlank() || artist.isBlank()) return@withContext null
        val url = "https://lyricsplus.binimum.org/v2/lyrics/get".toHttpUrl().newBuilder()
            .addQueryParameter("title", title)
            .addQueryParameter("artist", artist)
            .apply {
                if (durationSec > 0) addQueryParameter("duration", durationSec.toString())
                if (!album.isNullOrBlank()) addQueryParameter("album", album)
            }.build().toString()
        val root = LyricsClientSupport.json(LyricsClientSupport.get(client, url))?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return@withContext null
        val isWord = root.get("type")?.takeIf { it.isJsonPrimitive }?.asString.equals("Word", ignoreCase = true)
        val lines = root.get("lyrics")?.takeIf { it.isJsonArray }?.asJsonArray ?: return@withContext null
        val out = ArrayList<SyncedLine>()
        for (el in lines) {
            val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val lineTime = o.get("time")?.asLong?.toInt() ?: continue
            val syl = o.get("syllabus")?.takeIf { it.isJsonArray }?.asJsonArray
            val mainWords = ArrayList<Pair<Int, String>>()
            if (isWord && syl != null) {
                for (s in syl) {
                    val so = s.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    if (so.get("isBackground")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) continue
                    val text = so.get("text")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                    if (text.isBlank()) continue
                    mainWords.add((so.get("time")?.asLong ?: continue).toInt() to text)
                }
            }
            if (mainWords.isNotEmpty()) {
                val words = mainWords.mapIndexed { i, (t, text) ->
                    val startsNew = i == 0 || mainWords[i - 1].second.last().isWhitespace() || text.first().isWhitespace()
                    SyncedWord(time = t, word = text.trim(), startsNewWord = startsNew)
                }
                val lineText = buildString {
                    words.forEachIndexed { i, w -> if (i > 0 && w.startsNewWord) append(' '); append(w.word) }
                }
                out.add(SyncedLine(time = mainWords.first().first, line = lineText, words = words))
            } else {
                val text = o.get("text")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                if (text.isNotEmpty()) out.add(SyncedLine(time = lineTime, line = text))
            }
        }
        val sorted = out.sortedBy { it.time }
        if (sorted.isEmpty()) null else Lyrics(synced = sorted, areFromRemote = true)
    }
}

/** AMLL-Datenbank (api.amll.dev): von Nutzern erstellte Wort-Zeiten als TTML, kleiner Katalog. */
@Singleton
class AmllLyricsClient @Inject constructor(@FastOkHttpClient okHttpClient: OkHttpClient) {
    private val client = LyricsClientSupport.http(okHttpClient)

    suspend fun fetch(title: String, artist: String, durationSec: Int): Lyrics? = withContext(Dispatchers.IO) {
        if (title.isBlank() || artist.isBlank()) return@withContext null
        val searchUrl = "https://api.amll.dev/v1/lyrics/search".toHttpUrl().newBuilder()
            .addQueryParameter("musicName", title)
            .addQueryParameter("artistName", artist)
            .build().toString()
        val root = LyricsClientSupport.json(LyricsClientSupport.get(client, searchUrl))?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return@withContext null
        val items = root.get("data")?.takeIf { it.isJsonObject }?.asJsonObject?.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return@withContext null
        var bestId: Long? = null
        var bestScore = Int.MAX_VALUE
        for (el in items) {
            val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val id = o.get("id")?.takeIf { it.isJsonPrimitive }?.asLong ?: continue
            val artists = o.get("artistNames")?.takeIf { it.isJsonArray }?.asJsonArray?.joinToString(", ") { it.asString }.orEmpty()
            val names = o.get("musicNames")?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString }.orEmpty()
            for (name in names) {
                val score = LyricsClientSupport.matchScore(title, artist, 0, name, artists, null) ?: continue
                if (score < bestScore) { bestScore = score; bestId = id }
            }
        }
        val id = bestId ?: return@withContext null
        val getUrl = "https://api.amll.dev/v1/lyrics/get".toHttpUrl().newBuilder()
            .addQueryParameter("id", id.toString())
            .addQueryParameter("format", "ttml")
            .build().toString()
        val body = LyricsClientSupport.json(LyricsClientSupport.get(client, getUrl))?.takeIf { it.isJsonObject }?.asJsonObject
        val ttml = body?.get("data")?.takeIf { it.isJsonObject }?.asJsonObject?.get("lyrics")?.takeIf { it.isJsonPrimitive }?.asString
            ?: return@withContext null
        TtmlLyricsParser.parse(ttml)?.copy(areFromRemote = true)
    }
}

/** lrc.red: Datenbank mit TTML-Dokumenten, Treffer mit Wort-Zeiten werden bevorzugt. */
@Singleton
class LrcRedLyricsClient @Inject constructor(@FastOkHttpClient okHttpClient: OkHttpClient) {
    private val client = LyricsClientSupport.http(okHttpClient)

    private class Hit(val track: String?, val artist: String?, val durationSec: Int?, val word: Boolean, val url: String)

    suspend fun fetch(title: String, artist: String, album: String?, durationSec: Int): Lyrics? = withContext(Dispatchers.IO) {
        if (title.isBlank()) return@withContext null
        val first = search(
            buildList {
                add("track" to title)
                if (artist.isNotBlank()) add("artist" to artist)
                if (!album.isNullOrBlank()) add("album" to album)
                if (durationSec > 0) add("duration" to durationSec.toString())
            }
        )
        val hit = pick(first, title, artist, durationSec)
            ?: pick(search(listOf("q" to if (artist.isBlank()) title else "$artist - $title")), title, artist, durationSec)
            ?: return@withContext null
        val doc = LyricsClientSupport.get(client, hit.url) ?: return@withContext null
        TtmlLyricsParser.parse(doc)?.copy(areFromRemote = true)
    }

    private fun search(params: List<Pair<String, String>>): List<Hit> {
        val url = "https://lrc.red/api/v1".toHttpUrl().newBuilder().apply { params.forEach { (k, v) -> addQueryParameter(k, v) } }.build().toString()
        val root = LyricsClientSupport.json(LyricsClientSupport.get(client, url))?.takeIf { it.isJsonObject }?.asJsonObject ?: return emptyList()
        val results = root.get("results")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        return results.mapNotNull { el ->
            val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val link = o.get("lyricsUrl")?.takeIf { it.isJsonPrimitive }?.asString ?: return@mapNotNull null
            if (link.toHttpUrlOrNull()?.isHttps != true) return@mapNotNull null
            Hit(
                track = o.get("track_name")?.takeIf { it.isJsonPrimitive }?.asString,
                artist = o.get("artist_name")?.takeIf { it.isJsonPrimitive }?.asString,
                durationSec = o.get("duration")?.takeIf { it.isJsonPrimitive }?.asString?.toDoubleOrNull()?.toInt(),
                word = o.get("timing_type")?.takeIf { it.isJsonPrimitive }?.asString.equals("word", ignoreCase = true),
                url = link
            )
        }
    }

    private fun pick(hits: List<Hit>, title: String, artist: String, durationSec: Int): Hit? =
        hits.mapNotNull { h ->
            val s = LyricsClientSupport.matchScore(title, artist, durationSec, h.track, h.artist, h.durationSec) ?: return@mapNotNull null
            h to (if (h.word) s else s + 100)
        }.minByOrNull { it.second }?.first
}

/** Unison (unison.boidu.dev): Community-Datenbank, Antwort als TTML, LRC oder Klartext. */
@Singleton
class UnisonLyricsClient @Inject constructor(@FastOkHttpClient okHttpClient: OkHttpClient) {
    private val client = LyricsClientSupport.http(okHttpClient)

    suspend fun fetch(title: String, artist: String, album: String?, durationSec: Int): Lyrics? = withContext(Dispatchers.IO) {
        if (title.isBlank() || artist.isBlank()) return@withContext null
        val url = "https://unison.boidu.dev/lyrics".toHttpUrl().newBuilder()
            .addQueryParameter("song", title)
            .addQueryParameter("artist", artist)
            .apply {
                if (!album.isNullOrBlank()) addQueryParameter("album", album)
                if (durationSec > 0) addQueryParameter("duration", durationSec.toString())
            }.build().toString()
        val root = LyricsClientSupport.json(LyricsClientSupport.get(client, url))?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return@withContext null
        if (root.get("success")?.takeIf { it.isJsonPrimitive }?.asBoolean != true) return@withContext null
        val data = root.get("data")?.takeIf { it.isJsonObject }?.asJsonObject ?: return@withContext null
        val text = data.get("lyrics")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } ?: return@withContext null
        val format = data.get("format")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val syncType = data.get("syncType")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val lyrics = when {
            format.equals("ttml", ignoreCase = true) -> TtmlLyricsParser.parse(text)
            syncType.equals("plain", ignoreCase = true) -> null
            else -> LyricsUtils.parseLyrics(text)
        }
        lyrics?.takeIf { !it.synced.isNullOrEmpty() }?.copy(areFromRemote = true)
    }
}
