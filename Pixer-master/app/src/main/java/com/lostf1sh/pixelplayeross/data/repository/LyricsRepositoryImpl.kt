package com.lostf1sh.pixelplayeross.data.repository

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import com.lostf1sh.pixelplayeross.data.model.Lyrics
import com.lostf1sh.pixelplayeross.data.model.LyricsProviderId
import com.lostf1sh.pixelplayeross.data.model.LyricsProviders
import com.lostf1sh.pixelplayeross.data.model.LyricsSourcePreference
import com.lostf1sh.pixelplayeross.data.model.Song
import com.lostf1sh.pixelplayeross.data.model.SyncedLine
import com.lostf1sh.pixelplayeross.data.network.lyrics.BetterLyricsClient
import com.lostf1sh.pixelplayeross.data.network.lyrics.LrcLibApiService
import com.lostf1sh.pixelplayeross.data.network.lyrics.KuGouLyricsClient
import com.lostf1sh.pixelplayeross.data.network.lyrics.NetEaseLyricsClient
import com.lostf1sh.pixelplayeross.data.network.lyrics.QqMusicLyricsClient
import com.lostf1sh.pixelplayeross.data.network.lyrics.SimpMusicLyricsClient
import com.lostf1sh.pixelplayeross.data.preferences.UserPreferencesRepository
import com.lostf1sh.pixelplayeross.utils.LyricsUtils
import com.lostf1sh.pixelplayeross.utils.TtmlLyricsParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * Fragt die Songtext-Anbieter in der vom Nutzer eingestellten Reihenfolge ab (Einstellungen -> Songtext-Anbieter).
 * Der erste Anbieter mit zeitsynchronem Text gewinnt; liefern alle nur Text ohne Zeiten, gilt der erste davon.
 */
@Singleton
class LyricsRepositoryImpl @Inject constructor(
    private val deezerRepository: DeezerRepository,
    private val betterLyricsClient: BetterLyricsClient,
    private val lrcLibApiService: LrcLibApiService,
    private val netEaseClient: NetEaseLyricsClient,
    private val kuGouClient: KuGouLyricsClient,
    private val qqMusicClient: QqMusicLyricsClient,
    private val simpMusicClient: SimpMusicLyricsClient,
    private val lyricsPlusClient: com.lostf1sh.pixelplayeross.data.network.lyrics.LyricsPlusClient,
    private val amllClient: com.lostf1sh.pixelplayeross.data.network.lyrics.AmllLyricsClient,
    private val lrcRedClient: com.lostf1sh.pixelplayeross.data.network.lyrics.LrcRedLyricsClient,
    private val unisonClient: com.lostf1sh.pixelplayeross.data.network.lyrics.UnisonLyricsClient,
    private val paxsenixClient: com.lostf1sh.pixelplayeross.data.network.lyrics.PaxsenixLyricsClient,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val wordAlignmentManager: com.lostf1sh.pixelplayeross.data.ai.WordAlignmentManager
) : LyricsRepository {

    private data class CacheEntry(val lyrics: Lyrics?, val createdAtMs: Long)

    // Remembers results per song and per settings combination, so replaying a song never asks the servers again.
    private val cache = ConcurrentHashMap<String, CacheEntry>()

    override suspend fun getLyricsFromProvider(song: Song, providerId: String): Lyrics? {
        if (providerId == LyricsProviderId.AI_ALIGN) {
            // Erster zeilengenauer Text der anderen aktiven Anbieter, mit KI-Wortzeiten.
            val order = userPreferencesRepository.lyricsProvidersFlow.first()
                .filter { it.enabled && it.id != LyricsProviderId.AI_ALIGN }
            for (p in order) {
                val base = attempt { fetchFromProvider(song, p.id) } ?: continue
                if (base.synced.isNullOrEmpty()) continue
                return finalizeLyrics(song, base, enqueueAi = true, forceAi = true)
            }
            return null
        }
        return attempt { fetchFromProvider(song, providerId) }
            ?.let { finalizeLyrics(song, it, enqueueAi = false, forceAi = false) }
    }

    /** Die KI wirkt auf Texte von Anbietern, die in der Liste unterhalb von "KI-Wortzeiten" stehen. */
    private fun aiRanksAbove(providers: List<com.lostf1sh.pixelplayeross.data.model.LyricsProviderSetting>, source: String?): Boolean {
        val aiIndex = providers.indexOfFirst { it.id == LyricsProviderId.AI_ALIGN && it.enabled }
        if (aiIndex < 0) return false
        val sourceIndex = providers.indexOfFirst { it.id == source }
        return sourceIndex < 0 || aiIndex < sourceIndex
    }

    /**
     * Setzt KI-Wortzeiten (falls vorhanden bzw. in Berechnung) und danach, wenn aktiv, geschaetzte
     * Wortzeiten fuer alle Zeilen ein, die noch keine Wortzeiten haben.
     */
    private suspend fun finalizeLyrics(song: Song, lyrics: Lyrics, enqueueAi: Boolean, forceAi: Boolean): Lyrics {
        val enhanced = runCatching { wordAlignmentManager.enhance(song, lyrics, enqueueAi, forceAi) }.getOrDefault(lyrics)
        return applyAutoWordTiming(enhanced)
    }

    /** Ergaenzt bei zeilengenauen Texten geschaetzte Wortzeiten, wenn die Option aktiv ist. */
    private suspend fun applyAutoWordTiming(lyrics: Lyrics): Lyrics {
        val enabled = runCatching { userPreferencesRepository.autoWordTimingEnabledFlow.first() }.getOrDefault(false)
        if (!enabled) return lyrics
        val lines = lyrics.synced ?: return lyrics
        if (lines.isEmpty()) return lyrics
        // Anbieter mit echten Wortzeiten bleiben unveraendert.
        if (lines.any { !it.words.isNullOrEmpty() && it.wordsEndTime == null }) return lyrics
        return runCatching {
            lyrics.copy(synced = com.lostf1sh.pixelplayeross.utils.AutoWordTiming.enrichLines(lines))
        }.getOrDefault(lyrics)
    }

    override suspend fun setPreferredProvider(song: Song, providerId: String?) {
        userPreferencesRepository.setLyricsProviderOverride(song.id, providerId)
    }

    override suspend fun getStoredLyrics(song: Song): Pair<Lyrics, String>? = null

    override suspend fun getLyrics(
        song: Song,
        sourcePreference: LyricsSourcePreference,
        forceRefresh: Boolean
    ): Lyrics? {
        val configured = userPreferencesRepository.lyricsProvidersFlow.first()
        val override = userPreferencesRepository.lyricsProviderOverridesFlow.first()[song.id]
        val providers = if (override != null) {
            listOf(com.lostf1sh.pixelplayeross.data.model.LyricsProviderSetting(override, true)) +
                configured.filter { it.id != override }
        } else configured
        val autoWordTiming = runCatching { userPreferencesRepository.autoWordTimingEnabledFlow.first() }.getOrDefault(false)
        val key = "${song.id}|p=${LyricsProviders.serialize(providers)}|aw=${if (autoWordTiming) 1 else 0}"

        if (!forceRefresh) {
            cache[key]?.let { entry ->
                val fresh = entry.lyrics != null ||
                    System.currentTimeMillis() - entry.createdAtMs < MISS_CACHE_MS
                if (fresh) return entry.lyrics?.let { finalizeLyrics(song, it, enqueueAi = true, forceAi = aiRanksAbove(providers, it.provider)) }
            }
        }

        val lyrics = resolveLyrics(song, providers)
        if (cache.size >= MAX_CACHE_ENTRIES) cache.clear()
        cache[key] = CacheEntry(lyrics, System.currentTimeMillis())
        return lyrics?.let { finalizeLyrics(song, it, enqueueAi = true, forceAi = aiRanksAbove(providers, it.provider)) }
    }

    /**
     * Fragt die aktivierten Anbieter mit einem kleinen Vorsprung parallel ab (bis zu [PARALLEL_WINDOW]
     * gleichzeitig), wertet die Ergebnisse aber strikt in der vom Nutzer gewaehlten Reihenfolge aus:
     * Der erste Anbieter in der Liste mit zeitsynchronem Text gewinnt, sobald alle davor fertig sind.
     * Dadurch bleibt die Prioritaet erhalten, aber ein langsamer Anbieter bremst die anderen nicht aus.
     */
    private suspend fun resolveLyrics(
        song: Song,
        providers: List<com.lostf1sh.pixelplayeross.data.model.LyricsProviderSetting>
    ): Lyrics? = coroutineScope {
        val active = providers.filter { it.enabled }
        val jobs = arrayOfNulls<Deferred<Lyrics?>>(active.size)

        fun start(index: Int) {
            if (index >= active.size || jobs[index] != null) return
            val id = active[index].id
            jobs[index] = async { fetchFromProvider(song, id) }
        }

        for (i in 0 until minOf(PARALLEL_WINDOW, active.size)) start(i)

        var plainFallback: Lyrics? = null
        for (i in active.indices) {
            start(i + PARALLEL_WINDOW)
            val result = jobs[i]?.await() ?: continue
            if (result.hasSynced()) {
                coroutineContext.cancelChildren()
                return@coroutineScope result
            }
            if (plainFallback == null) plainFallback = result
        }
        plainFallback
    }

    private suspend fun fetchFromProvider(song: Song, id: String): Lyrics? = when (id) {
        LyricsProviderId.BETTERLYRICS -> fetchWordSynced(song)
        LyricsProviderId.DEEZER ->
            if (song.contentUriString.startsWith("deezer://")) fetchDeezerLyrics(song) else null
        LyricsProviderId.LRCLIB -> fetchLrcLib(song)
        LyricsProviderId.NETEASE -> fetchLrcProvider(song, id) { t, a, d -> netEaseClient.fetchLrc(t, a, d) }
        LyricsProviderId.KUGOU -> fetchLrcProvider(song, id) { t, a, d -> kuGouClient.fetchLrc(t, a, d) }
        LyricsProviderId.QQMUSIC -> fetchLrcProvider(song, id) { t, a, d -> qqMusicClient.fetchLrc(t, a, d) }
        LyricsProviderId.SIMPMUSIC -> fetchLrcProvider(song, id) { t, a, d -> simpMusicClient.fetchLrc(t, a, d) }
        LyricsProviderId.LYRICSPLUS -> fetchStructured(song, id) { t, a, album, d -> lyricsPlusClient.fetch(t, a, album, d) }
        LyricsProviderId.AMLL -> fetchStructured(song, id) { t, a, _, d -> amllClient.fetch(t, a, d) }
        LyricsProviderId.LRCRED -> fetchStructured(song, id) { t, a, album, d -> lrcRedClient.fetch(t, a, album, d) }
        LyricsProviderId.UNISON -> fetchStructured(song, id) { t, a, album, d -> unisonClient.fetch(t, a, album, d) }
        LyricsProviderId.PAXSENIX -> fetchStructured(song, id) { t, a, album, d -> paxsenixClient.fetch(t, a, album, d) }
        else -> null
    }

    /** Fuer Anbieter, die schon fertige Lyrics (mit oder ohne Wortzeiten) liefern. */
    private suspend fun fetchStructured(
        song: Song,
        providerId: String,
        fetch: suspend (title: String, artist: String, album: String?, durationSec: Int) -> Lyrics?
    ): Lyrics? {
        val title = cleanTitle(song.title).ifBlank { song.title.trim() }
        if (title.isBlank()) return null
        val result = attempt { fetch(title, primaryArtist(song), song.album.takeIf { it.isNotBlank() }, (song.duration / 1000L).toInt()) }
            ?: return null
        if (result.synced.isNullOrEmpty() || !result.fitsDuration(song.duration)) return null
        return result.copy(areFromRemote = true, provider = providerId)
    }

    // ---- Better Lyrics (word-synced) ----------------------------------------------------------

    private suspend fun fetchWordSynced(song: Song): Lyrics? {
        val artist = primaryArtist(song)
        val album = song.album
        val durationSeconds = (song.duration / 1000L).toInt()

        val titles = linkedSetOf(song.title.trim(), cleanTitle(song.title)).filter { it.isNotBlank() }
        for (title in titles) {
            val ttml = attempt { betterLyricsClient.fetchTtml(title, artist, album, durationSeconds) }
            if (ttml == null) continue
            val lyrics = TtmlLyricsParser.parse(ttml)
            if (lyrics == null) continue
            // A timeline that runs far past the song means a different version; don't use it.
            if (lyrics.fitsDuration(song.duration)) {
                return lyrics.copy(provider = LyricsProviderId.BETTERLYRICS)
            }
        }
        return null
    }

    // ---- Deezer (line-synced) -----------------------------------------------------------------

    private suspend fun fetchDeezerLyrics(song: Song): Lyrics? {
        val response = attempt { deezerRepository.getLyrics(song.id) }
        val items = response?.data?.attributes?.items
        if (items.isNullOrEmpty()) return null

        val plainLyricsList = mutableListOf<String>()
        val syncedLyricsList = mutableListOf<SyncedLine>()

        items.forEach { item ->
            val line = item.line ?: ""
            plainLyricsList.add(line)

            val millisecondsStr = item.milliseconds
            if (!millisecondsStr.isNullOrBlank()) {
                val time = millisecondsStr.toIntOrNull() ?: 0
                syncedLyricsList.add(SyncedLine(time = time, line = line))
            }
        }

        return Lyrics(
            plain = plainLyricsList.ifEmpty { null },
            synced = syncedLyricsList.ifEmpty { null },
            areFromRemote = true,
            provider = LyricsProviderId.DEEZER
        )
    }

    // ---- LRCLIB (line-synced) -----------------------------------------------------------------

    private suspend fun fetchLrcLib(song: Song): Lyrics? {
        val title = cleanTitle(song.title).ifBlank { song.title.trim() }
        val artist = primaryArtist(song)
        if (title.isBlank()) return null
        val durationSeconds = (song.duration / 1000L).toInt()

        val exact = attempt { lrcLibApiService.getLyrics(title, artist, song.album, durationSeconds) }
        val record = exact ?: attempt {
            lrcLibApiService.searchLyrics(trackName = title, artistName = artist.ifBlank { null })
        }?.filter { !it.syncedLyrics.isNullOrBlank() && abs(it.duration - durationSeconds) <= SEARCH_DURATION_TOLERANCE_S }
            ?.minByOrNull { abs(it.duration - durationSeconds) }

        val raw = record?.syncedLyrics?.takeIf { it.isNotBlank() }
            ?: record?.plainLyrics?.takeIf { it.isNotBlank() }
            ?: return null

        val parsed = LyricsUtils.parseLyrics(raw)
        if (parsed.synced.isNullOrEmpty() && parsed.plain.isNullOrEmpty()) return null
        return parsed.copy(areFromRemote = true, provider = LyricsProviderId.LRCLIB)
    }

    // ---- Zusaetzliche zeilengenaue Anbieter (NetEase, KuGou, QQ Music, SimpMusic) ------------------

    /** Gemeinsamer Ablauf fuer alle zusaetzlichen Anbieter, die einen LRC-Text (mit Zeitstempeln) liefern. */
    private suspend fun fetchLrcProvider(
        song: Song,
        providerId: String,
        fetch: suspend (title: String, artist: String, durationMs: Long) -> String?
    ): Lyrics? {
        val title = cleanTitle(song.title).ifBlank { song.title.trim() }
        val artist = primaryArtist(song)
        if (title.isBlank()) return null
        val raw = attempt { fetch(title, artist, song.duration) } ?: return null
        val parsed = LyricsUtils.parseLyrics(raw)
        if (parsed.synced.isNullOrEmpty()) return null
        return parsed.copy(areFromRemote = true, provider = providerId)
    }

    // ---- helpers ------------------------------------------------------------------------------

    private fun primaryArtist(song: Song): String =
        song.artists.firstOrNull { it.name.isNotBlank() }?.name?.trim()
            ?: song.artist.trim()

    /** Removes "(feat. X)", "(Remastered 2011)", "- Radio Edit" and similar decorations. */
    private fun cleanTitle(title: String): String =
        title
            .replace(TITLE_BRACKETS, "")
            .replace(TITLE_SUFFIX, "")
            .trim()

    private fun Lyrics.hasSynced(): Boolean = !synced.isNullOrEmpty()

    private fun Lyrics.fitsDuration(durationMs: Long): Boolean {
        if (durationMs <= 0L) return true
        val lastLine = synced?.lastOrNull() ?: return true
        return lastLine.time <= durationMs + DURATION_TOLERANCE_MS
    }

    /** Runs a network call; any failure except cancellation counts as "nothing found". */
    private suspend fun <T> attempt(block: suspend () -> T?): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    // ---- unchanged parts of the interface -----------------------------------------------------

    override suspend fun fetchFromRemote(song: Song): Result<Pair<Lyrics, String>> {
        val lyrics = getLyrics(song, LyricsSourcePreference.API_FIRST, true)
        return if (lyrics != null) {
            Result.success(lyrics to (lyrics.plain?.joinToString("\n") ?: ""))
        } else {
            Result.failure(NoLyricsFoundException("No lyrics found"))
        }
    }

    override suspend fun searchRemote(song: Song): Result<Pair<String, List<LyricsSearchResult>>> =
        Result.failure(Exception("Not implemented"))

    override suspend fun searchRemoteByQuery(title: String, artist: String?): Result<Pair<String, List<LyricsSearchResult>>> =
        Result.failure(Exception("Not implemented"))

    override suspend fun updateLyrics(songId: Long, lyricsContent: String) { }

    override suspend fun resetLyrics(songId: Long) {
        cache.keys.removeAll { it.startsWith("$songId|") }
    }

    override suspend fun resetAllLyrics() {
        cache.clear()
    }

    override fun clearCache() {
        cache.clear()
    }

    override suspend fun scanAndAssignLocalLrcFiles(
        songs: List<Song>,
        onProgress: suspend (current: Int, total: Int) -> Unit
    ): Int = 0

    private companion object {
        const val MISS_CACHE_MS = 20 * 60 * 1000L
        const val MAX_CACHE_ENTRIES = 200
        const val DURATION_TOLERANCE_MS = 20_000L
        const val SEARCH_DURATION_TOLERANCE_S = 3.0
        const val PARALLEL_WINDOW = 3

        val TITLE_BRACKETS = Regex(
            """\s*[(\[][^)\]]*\b(?:feat\.?|ft\.?|featuring|with|remaster(?:ed)?|version|edit|mono|stereo|deluxe|bonus)\b[^)\]]*[)\]]""",
            RegexOption.IGNORE_CASE
        )
        val TITLE_SUFFIX = Regex(
            """\s+-\s+(?:\d{4}\s+)?(?:remaster(?:ed)?|.*\bversion\b|.*\bedit\b|mono|stereo).*$""",
            RegexOption.IGNORE_CASE
        )
    }
}
