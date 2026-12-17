package com.lostf1sh.pixelplayeross.data.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.media.MediaExtractor
import android.net.Uri
import android.util.Log
import com.lostf1sh.pixelplayeross.data.model.Lyrics
import com.lostf1sh.pixelplayeross.data.model.Song
import com.lostf1sh.pixelplayeross.data.model.SyncedLine
import com.lostf1sh.pixelplayeross.data.model.SyncedWord
import com.lostf1sh.pixelplayeross.data.preferences.UserPreferencesRepository
import com.lostf1sh.pixelplayeross.data.repository.DeezerRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class AiModelStatus(
    val installed: Boolean = false,
    val sizeBytes: Long = 0L,
    val downloading: Boolean = false,
    val progress: Float = 0f,
    val error: String? = null
)

enum class AiMenuState { OFF, NO_MODEL, READY }

/** Fortschritt der KI-Berechnung fuer einen Song. */
data class AiJobProgress(
    val songId: String,
    val fraction: Float = 0f,
    val queued: Boolean = true,
    val etaSeconds: Int? = null
)

/** Zeiten der Woerter einer Zeile (aus der KI-Ausrichtung). */
class AlignedLine(val index: Int, val times: IntArray, val endTime: Int)

/**
 * Berechnet Wortzeiten fuer zeilengenaue Songtexte direkt auf dem Geraet:
 * Audio laden -> auf 16 kHz Mono dekodieren -> wav2vec2-CTC-Modell (onnxruntime) -> Forced Alignment
 * pro Zeile innerhalb des durch die Zeilenzeiten vorgegebenen Fensters.
 * Jeder Fehler fuehrt nur dazu, dass nichts gespeichert wird (die App nutzt dann die geschaetzten Zeiten).
 */
@Singleton
class WordAlignmentManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val deezerRepository: dagger.Lazy<DeezerRepository>,
    private val userPreferencesRepository: UserPreferencesRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobLimiter = Semaphore(1)
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val failedThisSession = ConcurrentHashMap.newKeySet<String>()

    private val _modelStatus = MutableStateFlow(AiModelStatus())
    val modelStatus: StateFlow<AiModelStatus> = _modelStatus.asStateFlow()

    private val _activity = MutableStateFlow<String?>(null)
    val activity: StateFlow<String?> = _activity.asStateFlow()

    private val _report = MutableStateFlow("")
    val report: StateFlow<String> = _report.asStateFlow()

    private val _jobs = MutableStateFlow<Map<String, AiJobProgress>>(emptyMap())
    val jobs: StateFlow<Map<String, AiJobProgress>> = _jobs.asStateFlow()
    private val jobStart = ConcurrentHashMap<String, Long>()

    private fun setProgress(songId: String, fraction: Float) {
        val f = fraction.coerceIn(0f, 1f)
        val start = jobStart[songId] ?: System.currentTimeMillis().also { jobStart[songId] = it }
        val elapsed = (System.currentTimeMillis() - start) / 1000f
        val eta = if (f >= 0.04f) ((elapsed * (1f - f)) / f).toInt() + 1 else null
        _jobs.update { it + (songId to AiJobProgress(songId, f, queued = false, etaSeconds = eta)) }
    }

    private fun clearProgress(songId: String) {
        jobStart.remove(songId)
        _jobs.update { it - songId }
    }

    /** Zustand fuer die Anzeige im Songtext-Menue: aus, Modell fehlt oder bereit. */
    val menuState: kotlinx.coroutines.flow.Flow<AiMenuState> = kotlinx.coroutines.flow.combine(
        userPreferencesRepository.aiWordAlignmentEnabledFlow,
        userPreferencesRepository.lyricsProvidersFlow,
        _modelStatus
    ) { switchOn, providers, model ->
        val aiIndex = providers.indexOfFirst { it.id == com.lostf1sh.pixelplayeross.data.model.LyricsProviderId.AI_ALIGN && it.enabled }
        val providerOn = aiIndex >= 0 && aiIndex < providers.size - 1
        when {
            !switchOn && !providerOn -> AiMenuState.OFF
            !model.installed -> AiMenuState.NO_MODEL
            else -> AiMenuState.READY
        }
    }

    private val _inspecting = MutableStateFlow(false)
    val inspecting: StateFlow<Boolean> = _inspecting.asStateFlow()

    /** Song-ID, fuer die neue Wortzeiten vorliegen ("*" = Modell wurde installiert, alles neu pruefen). */
    private val _completed = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val completed: SharedFlow<String> = _completed.asSharedFlow()

    private val modelDir get() = File(context.filesDir, "ai/wav2vec2")
    private val modelFile get() = File(modelDir, "model.onnx")
    private val vocabFile get() = File(modelDir, "vocab.json")
    private val timingDir get() = File(context.filesDir, "ai/timings")

    init {
        refreshModelStatus()
    }

    // ---------------------------------------------------------------- Modell

    private fun refreshModelStatus(error: String? = null) {
        val f = modelFile
        val installed = f.exists() && f.length() > MIN_MODEL_BYTES
        _modelStatus.update {
            it.copy(installed = installed, sizeBytes = if (installed) f.length() else 0L, error = error ?: it.error)
        }
    }

    fun downloadModel() {
        if (_modelStatus.value.downloading) return
        _modelStatus.update { it.copy(downloading = true, progress = 0f, error = null) }
        scope.launch {
            try {
                modelDir.mkdirs()
                downloadTo(MODEL_URL, modelFile) { done, total ->
                    if (total > 0) _modelStatus.update { it.copy(progress = (done.toFloat() / total).coerceIn(0f, 1f)) }
                }
                // Vokabular ist optional, es gibt eine eingebaute Ersatzliste.
                runCatching { downloadTo(VOCAB_URL, vocabFile) { _, _ -> } }
                _modelStatus.update { it.copy(downloading = false, progress = 1f, error = null) }
                refreshModelStatus()
                _completed.tryEmit("*")
            } catch (e: Exception) {
                Log.e(TAG, "Modell-Download fehlgeschlagen", e)
                File(modelFile.path + ".part").delete()
                _modelStatus.update { it.copy(downloading = false, error = "Download fehlgeschlagen: ${e.javaClass.simpleName}: ${e.message}") }
                refreshModelStatus(error = "Download fehlgeschlagen: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /** Anzahl laufender und wartender Berechnungen. */
    fun busyCount(): Int = inFlight.size

    /** Laedt die Lyrics des aktuellen Songs neu (z. B. nach dem Einschalten). */
    fun requestRefresh() {
        _completed.tryEmit("*")
    }

    fun deleteModel() {
        runCatching { modelDir.deleteRecursively() }
        runCatching { timingDir.deleteRecursively() }
        _modelStatus.value = AiModelStatus()
        _report.value = ""
    }

    private fun downloadTo(url: String, target: File, onProgress: (Long, Long) -> Unit) {
        val client = okHttpClient.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()
        client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code} fuer $url")
            val body = resp.body
            val total = body.contentLength()
            val part = File(target.path + ".part")
            part.parentFile?.mkdirs()
            body.byteStream().use { input ->
                part.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastReport = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (done - lastReport > 256 * 1024) {
                            onProgress(done, total)
                            lastReport = done
                        }
                    }
                    onProgress(done, total)
                }
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) error("Datei konnte nicht gespeichert werden")
        }
    }

    /** Laedt das Modell, liest Ein-/Ausgaben aus und fuehrt einen kurzen Testlauf aus. */
    fun inspectModel() {
        if (_inspecting.value) return
        _inspecting.value = true
        scope.launch {
            val text = try {
                inspectModelInternal()
            } catch (e: Throwable) {
                Log.e(TAG, "Modellpruefung fehlgeschlagen", e)
                "Pruefung fehlgeschlagen: ${e.javaClass.simpleName}: ${e.message}"
            }
            _report.value = text
            _inspecting.value = false
        }
    }

    private fun inspectModelInternal(): String {
        if (!modelStatus.value.installed) return "Modell ist nicht installiert."
        val sb = StringBuilder()
        sb.appendLine("Modell: ${modelFile.length() / 1_000_000} MB")
        val env = OrtEnvironment.getEnvironment()
        val start = System.currentTimeMillis()
        createSession(env).use { session ->
            sb.appendLine("Laden: ${System.currentTimeMillis() - start} ms")
            session.inputInfo.forEach { (name, info) -> sb.appendLine("Eingabe $name: ${info.info}") }
            session.outputInfo.forEach { (name, info) -> sb.appendLine("Ausgabe $name: ${info.info}") }
            val vocab = loadVocab()
            sb.appendLine("Vokabular: ${vocab.size} Zeichen, Blank=${BLANK_ID}, Trenner=${vocab['|']}")
            val t0 = System.currentTimeMillis()
            val frames = runModel(env, session, FloatArray(TARGET_RATE * 2) { i -> ((i % 50) - 25) / 250f })
            sb.appendLine("Testlauf (2 s Audio): ${System.currentTimeMillis() - t0} ms, ${frames.size} Frames x ${frames.firstOrNull()?.size ?: 0} Klassen")
        }
        sb.append("Ergebnis: OK")
        return sb.toString()
    }

    private fun createSession(env: OrtEnvironment): OrtSession {
        val opts = OrtSession.SessionOptions()
        opts.setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 6))
        return env.createSession(modelFile.path, opts)
    }

    // ------------------------------------------------------------ Schnittstelle

    /**
     * Setzt vorhandene KI-Wortzeiten ein. Fehlen sie und ist die Funktion samt Modell bereit,
     * wird die Berechnung im Hintergrund gestartet (mit [enqueue]).
     * Texte ohne Zeiten (nur Klartext) bekommen bei aktivem Schalter komplette Zeilen- und Wortzeiten.
     */
    suspend fun enhance(song: Song, lyrics: Lyrics, enqueue: Boolean, force: Boolean = false): Lyrics {
        val enabled = runCatching { userPreferencesRepository.aiWordAlignmentEnabledFlow.first() }.getOrDefault(false)
        val offset = runCatching { userPreferencesRepository.aiTimingOffsetMsFlow.first() }.getOrDefault(0)
        val lines = lyrics.synced
        if (lines.isNullOrEmpty()) return enhancePlain(song, lyrics, enqueue, enabled, offset)
        // Anbieter mit echten Wortzeiten (ohne geschaetztes Ende) bleiben unveraendert.
        if (lines.any { !it.words.isNullOrEmpty() && it.wordsEndTime == null }) return lyrics
        if (!enabled && !force) return lyrics

        val file = cacheFile(song, lines)
        if (file.exists()) {
            readCache(file)?.let { return applyAligned(lyrics, it, offset) }
        }
        if (enqueue && modelStatus.value.installed) {
            val entries = lines.mapIndexedNotNull { i, line ->
                if (line.line.none { it.isLetter() }) null
                else Entry(i, line.line, line.time, lines.getOrNull(i + 1)?.time)
            }
            enqueueJob(song, entries, global = false, file = file)
        }
        return lyrics
    }

    private fun enhancePlain(song: Song, lyrics: Lyrics, enqueue: Boolean, enabled: Boolean, offset: Int): Lyrics {
        val plain = lyrics.plain ?: return lyrics
        if (!enabled) return lyrics
        val entries = plain.mapIndexedNotNull { i, text ->
            if (text.none { it.isLetter() }) null else Entry(i, text, null, null)
        }
        if (entries.size < 4) return lyrics
        val file = plainCacheFile(song, plain)
        if (file.exists()) {
            readCache(file)?.let { return applyPlain(lyrics, plain, it, offset) }
        }
        if (enqueue && modelStatus.value.installed) enqueueJob(song, entries, global = true, file = file)
        return lyrics
    }

    private fun cacheFile(song: Song, lines: List<SyncedLine>): File {
        val hash = lines.joinToString("\n") { "${it.time}|${it.line}" }.hashCode().toUInt().toString(16)
        return File(timingDir, "${safeId(song)}_$hash.json")
    }

    private fun plainCacheFile(song: Song, plain: List<String>): File {
        val hash = plain.joinToString("\n").hashCode().toUInt().toString(16)
        return File(timingDir, "p_${safeId(song)}_$hash.json")
    }

    private fun safeId(song: Song) = song.id.replace(Regex("[^A-Za-z0-9_-]"), "_")

    private fun readCache(file: File): List<AlignedLine>? = runCatching {
        val root = JSONObject(file.readText())
        val arr = root.getJSONArray("lines")
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            val t = o.getJSONArray("t")
            AlignedLine(o.getInt("i"), IntArray(t.length()) { k -> t.getInt(k) }, o.getInt("e"))
        }
    }.getOrNull()

    private fun writeCache(file: File, aligned: List<AlignedLine>) {
        timingDir.mkdirs()
        val arr = JSONArray()
        aligned.forEach { line ->
            arr.put(JSONObject().put("i", line.index).put("t", JSONArray(line.times.toList())).put("e", line.endTime))
        }
        file.writeText(JSONObject().put("v", 2).put("lines", arr).toString())
        timingDir.listFiles()?.sortedBy { it.lastModified() }?.let { files ->
            if (files.size > MAX_CACHE_FILES) files.take(files.size - MAX_CACHE_FILES).forEach { it.delete() }
        }
    }

    private fun applyAligned(lyrics: Lyrics, aligned: List<AlignedLine>, offset: Int): Lyrics {
        val lines = lyrics.synced ?: return lyrics
        val byIndex = aligned.associateBy { it.index }
        val newLines = lines.mapIndexed { index, line ->
            val a = byIndex[index] ?: return@mapIndexed line
            val tokens = tokensOf(line.line)
            if (tokens.size != a.times.size) return@mapIndexed line
            line.copy(
                words = tokens.mapIndexed { i, token ->
                    SyncedWord(time = max(0, a.times[i] + offset), word = token, startsNewWord = true)
                },
                wordsEndTime = a.endTime + offset
            )
        }
        return lyrics.copy(synced = newLines)
    }

    /** Baut aus Klartext mit KI-Zeiten zeitsynchronen Text. Die erste Wortzeit ist zugleich die Zeilenzeit. */
    private fun applyPlain(lyrics: Lyrics, plain: List<String>, aligned: List<AlignedLine>, offset: Int): Lyrics {
        if (aligned.isEmpty()) return lyrics
        val byIndex = aligned.associateBy { it.index }
        val result = ArrayList<SyncedLine>()
        plain.forEachIndexed { index, text ->
            val a = byIndex[index] ?: return@forEachIndexed
            val tokens = tokensOf(text)
            if (tokens.size != a.times.size || tokens.isEmpty()) return@forEachIndexed
            val times = a.times.map { max(0, it + offset) }
            result.add(
                SyncedLine(
                    time = times.first(),
                    line = text.trim(),
                    words = tokens.mapIndexed { i, token -> SyncedWord(times[i], token, true) },
                    wordsEndTime = a.endTime + offset
                )
            )
        }
        val sorted = result.sortedBy { it.time }
        return if (sorted.isEmpty()) lyrics else lyrics.copy(synced = sorted)
    }

    // ------------------------------------------------------------------ Job

    private class Entry(val index: Int, val text: String, val startMs: Int?, val nextMs: Int?)

    private fun enqueueJob(song: Song, entries: List<Entry>, global: Boolean, file: File) {
        if (entries.isEmpty()) return
        val key = file.name
        if (failedThisSession.contains(key)) return
        if (inFlight.size >= MAX_QUEUE) return
        if (!inFlight.add(key)) return
        _jobs.update { it + (song.id to AiJobProgress(song.id, 0f, queued = true, etaSeconds = null)) }
        scope.launch {
            try {
                jobLimiter.withPermit {
                    runJob(song, entries, global, file)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "KI-Wortzeiten fehlgeschlagen", e)
                failedThisSession.add(key)
                _report.value = "Fehler bei \"${song.title}\": ${e.javaClass.simpleName}: ${e.message}"
            } finally {
                inFlight.remove(key)
                clearProgress(song.id)
                _activity.value = null
            }
        }
    }

    private suspend fun runJob(song: Song, entries: List<Entry>, global: Boolean, cacheFile: File) {
        val t0 = System.currentTimeMillis()
        jobStart[song.id] = t0
        setProgress(song.id, 0f)
        _activity.value = "Audio laden: ${song.title}"
        val audio = withContext(Dispatchers.IO) { loadAudio(song) }
        val tAudio = System.currentTimeMillis()
        setProgress(song.id, 0.12f)
        if (audio.size < TARGET_RATE * 5) error("Audio zu kurz oder nicht lesbar (${audio.size} Samples)")

        val vocab = loadVocab()
        val german = isGerman(entries.map { it.text })
        val totalFrames = audio.size / SAMPLES_PER_FRAME
        val env = OrtEnvironment.getEnvironment()

        // Nur Bereiche mit Text berechnen (Instrumentalteile werden uebersprungen).
        val audioMs = (audio.size / 16L).toInt()
        val segments: List<IntArray> = if (global) {
            listOf(intArrayOf(0, audioMs))
        } else {
            mergeSegments(entries, audioMs)
        }
        val neededSamples = segments.sumOf { (it[1] - it[0]).toLong() * 16L }.coerceAtLeast(1L)
        val slots = arrayOfNulls<FloatArray>(totalFrames + 2)
        var processed = 0L

        withContext(Dispatchers.Default) {
            createSession(env).use { session ->
                for (seg in segments) {
                    val frameStart = seg[0] / FRAME_MS
                    var sampleOffset = frameStart * SAMPLES_PER_FRAME
                    val sampleEnd = min(audio.size, seg[1] * 16)
                    while (sampleOffset < sampleEnd) {
                        ensureActive()
                        _activity.value = "KI analysiert: ${song.title} (${(processed * 100L / neededSamples).toInt()} %)"
                        setProgress(song.id, 0.12f + 0.8f * (processed.toFloat() / neededSamples))
                        val end = min(sampleEnd, sampleOffset + CHUNK_SAMPLES)
                        val chunk = audio.copyOfRange(sampleOffset, end)
                        if (chunk.size >= MIN_CHUNK_SAMPLES) {
                            val frames = runModel(env, session, chunk)
                            val base = sampleOffset / SAMPLES_PER_FRAME
                            for (k in frames.indices) {
                                if (base + k < slots.size) slots[base + k] = frames[k]
                            }
                        }
                        processed += (end - sampleOffset)
                        sampleOffset = end
                    }
                }
            }
        }
        val tModel = System.currentTimeMillis()
        val classes = slots.firstOrNull { it != null }?.size ?: error("Modell lieferte keine Ausgabe")
        if (BLANK_ID >= classes || vocab.values.any { it >= classes }) {
            error("Vokabular passt nicht zum Modell (Klassen=$classes)")
        }
        val blank = blankFrame(classes)
        val emissions: List<FloatArray> = slots.map { it ?: blank }

        setProgress(song.id, 0.93f)
        _activity.value = "Wortzeiten berechnen: ${song.title}"
        val aligned = ArrayList<AlignedLine>()
        var scoreSum = 0f
        var retried = 0
        if (global) {
            val result = alignGlobal(emissions, vocab, entries, german)
            if (result != null) {
                aligned.addAll(result.first)
                scoreSum = result.second * aligned.size
            }
        } else {
            for (entry in entries) {
                var result = alignWindow(emissions, vocab, entry, german, PRE_MS, POST_MS)
                if (result == null) {
                    result = alignWindow(emissions, vocab, entry, german, RETRY_PRE_MS, RETRY_POST_MS)
                    if (result != null) retried++
                }
                if (result != null) {
                    aligned.add(result.first)
                    scoreSum += result.second
                }
            }
        }
        writeCache(cacheFile, aligned)
        val avg = if (aligned.isEmpty()) 0f else scoreSum / aligned.size
        _report.value = "Zuletzt: \"${song.title}\" (${if (global) "Text ohne Zeiten" else "Zeilentext"}, " +
            "${if (german) "Deutsch-Zuordnung" else "Englisch"}) - ${aligned.size} von ${entries.size} Zeilen ausgerichtet" +
            (if (retried > 0) " ($retried im zweiten Versuch)" else "") +
            ", mittlerer Score ${"%.2f".format(avg)} (0 = perfekt). " +
            "Dauer: Audio ${(tAudio - t0) / 1000} s, Modell ${(tModel - tAudio) / 1000} s, " +
            "Ausrichtung ${(System.currentTimeMillis() - tModel) / 1000} s."
        _completed.tryEmit(song.id)
    }

    /** Fasst die Textbereiche zu Zeitfenstern zusammen (mit Rand), Ergebnis in Millisekunden. */
    private fun mergeSegments(entries: List<Entry>, audioMs: Int): List<IntArray> {
        val raw = entries.mapNotNull { e ->
            val start = e.startMs ?: return@mapNotNull null
            val end = min(e.nextMs ?: (start + 10_000), start + MAX_LINE_WINDOW_MS)
            intArrayOf(max(0, start - RETRY_PRE_MS - 200), min(audioMs, end + RETRY_POST_MS + 200))
        }.sortedBy { it[0] }
        val merged = ArrayList<IntArray>()
        for (r in raw) {
            val last = merged.lastOrNull()
            if (last != null && r[0] <= last[1] + 500) {
                if (r[1] > last[1]) last[1] = r[1]
            } else merged.add(r.copyOf())
        }
        return merged.filter { it[1] > it[0] }
    }

    private fun blankFrame(size: Int): FloatArray = FloatArray(size) { if (it == BLANK_ID) 0f else -20f }

    private class LabelSeq(val delimiter: Int?) {
        val labels = ArrayList<Int>()
        var wroteAny = false
        /** Fuegt die Woerter einer Zeile hinzu; liefert erstes/letztes Label je Wort (-1 = ohne Buchstaben). */
        fun addTokens(tokenLabels: List<IntArray>): Pair<IntArray, IntArray> {
            val first = IntArray(tokenLabels.size) { -1 }
            val last = IntArray(tokenLabels.size) { -1 }
            tokenLabels.forEachIndexed { i, ids ->
                if (ids.isEmpty()) return@forEachIndexed
                if (wroteAny && delimiter != null) labels.add(delimiter)
                first[i] = labels.size
                ids.forEach { labels.add(it) }
                last[i] = labels.size - 1
                wroteAny = true
            }
            return Pair(first, last)
        }
    }

    private fun alignWindow(
        emissions: List<FloatArray>,
        vocab: Map<Char, Int>,
        entry: Entry,
        german: Boolean,
        preMs: Int,
        postMs: Int
    ): Pair<AlignedLine, Float>? {
        val start = entry.startMs ?: return null
        val nextTime = entry.nextMs
        val tokens = tokensOf(entry.text)
        if (tokens.isEmpty()) return null
        val seq = LabelSeq(vocab['|'])
        val (firstLabel, lastLabel) = seq.addTokens(tokens.map { labelsOf(it, vocab, german) })
        val labels = seq.labels
        if (labels.size < 2) return null

        val windowEndMs = min(nextTime ?: (start + 10_000), start + MAX_LINE_WINDOW_MS) + postMs
        val fromFrame = max(0, (start - preMs) / FRAME_MS)
        val toFrame = min(emissions.size, windowEndMs / FRAME_MS + 1)
        if (toFrame - fromFrame < labels.size + 2) return null

        val result = CtcAligner.align(emissions, fromFrame, toFrame, labels.toIntArray(), BLANK_ID) ?: return null
        if (result.score < MIN_SCORE) return null

        val times = wordTimes(tokens.size, firstLabel, result, fromFrame, start)
        val lastToken = lastLabel.last { it >= 0 }
        val lastCharEnd = (fromFrame + result.lastFrames[lastToken] + 1) * FRAME_MS
        val limit = (nextTime ?: Int.MAX_VALUE) - 40
        var end = lastCharEnd + 350
        if (end > limit) end = limit
        if (end < times.last() + 200) end = times.last() + 200
        return Pair(AlignedLine(entry.index, times, end), result.score)
    }

    private fun wordTimes(count: Int, firstLabel: IntArray, result: CtcAligner.Result, fromFrame: Int, minStart: Int): IntArray {
        val times = IntArray(count) { -1 }
        for (i in 0 until count) {
            val first = firstLabel[i]
            if (first >= 0) times[i] = max(0, (fromFrame + result.firstFrames[first]) * FRAME_MS - FRAME_MS)
        }
        // Woerter ohne erkennbare Buchstaben bekommen die Zeit des Vorgaengers.
        var last = minStart
        for (i in times.indices) {
            if (times[i] < 0) times[i] = last
            times[i] = max(times[i], last)
            last = times[i]
        }
        // Streng aufsteigend machen, damit die Faerbung keine Spruenge bekommt.
        for (i in 1 until times.size) if (times[i] <= times[i - 1]) times[i] = times[i - 1] + 1
        return times
    }

    /** Ein einziger Durchlauf ueber den ganzen Song fuer Texte ohne Zeiten. */
    private fun alignGlobal(
        emissions: List<FloatArray>,
        vocab: Map<Char, Int>,
        entries: List<Entry>,
        german: Boolean
    ): Pair<List<AlignedLine>, Float>? {
        val seq = LabelSeq(vocab['|'])
        class Info(val entry: Entry, val tokens: List<String>, val first: IntArray, val last: IntArray)
        val infos = ArrayList<Info>()
        for (entry in entries) {
            val tokens = tokensOf(entry.text)
            if (tokens.isEmpty()) continue
            val (first, last) = seq.addTokens(tokens.map { labelsOf(it, vocab, german) })
            if (first.all { it < 0 }) continue
            infos.add(Info(entry, tokens, first, last))
        }
        val labels = seq.labels
        if (labels.size < 10) return null
        val states = 2L * labels.size + 1
        if (states * emissions.size > MAX_GLOBAL_CELLS) error("Song zu lang fuer die Ausrichtung ohne Zeitangaben")

        val result = CtcAligner.align(emissions, 0, emissions.size, labels.toIntArray(), BLANK_ID) ?: return null
        if (result.score < MIN_SCORE_GLOBAL) return null

        val out = ArrayList<AlignedLine>()
        infos.forEachIndexed { n, info ->
            val times = wordTimes(info.tokens.size, info.first, result, 0, 0)
            val lastToken = info.last.last { it >= 0 }
            val lastCharEnd = (result.lastFrames[lastToken] + 1) * FRAME_MS
            val nextStart = infos.getOrNull(n + 1)?.let { nx ->
                val ft = nx.first.first { it >= 0 }
                max(0, result.firstFrames[ft] * FRAME_MS - FRAME_MS)
            } ?: Int.MAX_VALUE
            var end = lastCharEnd + 350
            if (end > nextStart - 40) end = nextStart - 40
            if (end < times.last() + 200) end = times.last() + 200
            out.add(AlignedLine(info.entry.index, times, end))
        }
        return Pair(out, result.score)
    }

    // ------------------------------------------------------------ Hilfsfunktionen

    private fun tokensOf(text: String): List<String> =
        text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }

    private val germanHints = setOf(
        "ich", "du", "und", "nicht", "der", "die", "das", "ist", "wir", "mit", "ein", "eine", "mein", "dich",
        "mich", "sie", "es", "auf", "für", "wie", "was", "wenn", "aber", "noch", "nur", "immer", "dir", "mir",
        "bin", "hab", "kein", "dein", "uns", "von", "zu", "im", "den", "dem", "auch", "so", "ja", "nein"
    )

    private fun isGerman(texts: List<String>): Boolean {
        val words = texts.flatMap { t -> t.lowercase().split(Regex("[^a-zäöüß']+")).filter { it.isNotEmpty() } }
        if (words.size < 8) return false
        val hits = words.count { it in germanHints }
        val umlaut = texts.any { t -> t.any { it in "äöüßÄÖÜ" } }
        return hits >= max(4, (words.size * 0.12).toInt()) || (umlaut && hits >= 3)
    }

    /** Naeherung der deutschen Aussprache in englischer Buchstabenschreibung (das Modell kennt Englisch). */
    private fun germanPhonetic(word: String): String {
        val w = word.lowercase().filter { it.isLetter() || it == '\'' }
        val sb = StringBuilder()
        val vowels = "aeiouäöüy"
        var i = 0
        while (i < w.length) {
            val c = w[i]
            val prev = w.getOrNull(i - 1)
            val next = w.getOrNull(i + 1)
            val rest = w.substring(i)
            when {
                rest.startsWith("tsch") -> { sb.append("CH"); i += 4 }
                rest.startsWith("sch") -> { sb.append("SH"); i += 3 }
                rest.startsWith("ch") -> { sb.append(if (prev != null && prev in "aou") "K" else "SH"); i += 2 }
                rest.startsWith("ck") -> { sb.append("K"); i += 2 }
                rest.startsWith("pf") || rest.startsWith("ph") -> { sb.append("F"); i += 2 }
                rest.startsWith("qu") -> { sb.append("KV"); i += 2 }
                rest.startsWith("tz") -> { sb.append("TS"); i += 2 }
                rest.startsWith("ei") || rest.startsWith("ai") || rest.startsWith("ey") || rest.startsWith("ay") -> { sb.append("AI"); i += 2 }
                rest.startsWith("eu") || rest.startsWith("äu") -> { sb.append("OI"); i += 2 }
                rest.startsWith("ie") -> { sb.append("EE"); i += 2 }
                rest.startsWith("sp") && i == 0 -> { sb.append("SHP"); i += 2 }
                rest.startsWith("st") && i == 0 -> { sb.append("SHT"); i += 2 }
                c == 'h' && prev != null && prev in vowels && (next == null || next !in vowels) -> i += 1
                c == 'ä' || c == 'ö' -> { sb.append("E"); i += 1 }
                c == 'ü' || c == 'y' -> { sb.append("U"); i += 1 }
                c == 'ß' -> { sb.append("S"); i += 1 }
                c == 'z' -> { sb.append("TS"); i += 1 }
                c == 'w' -> { sb.append("V"); i += 1 }
                c == 'v' -> { sb.append("F"); i += 1 }
                c == 'j' -> { sb.append("Y"); i += 1 }
                c == 'x' -> { sb.append("KS"); i += 1 }
                c == 's' && next != null && next in vowels && (prev == null || prev in vowels) -> { sb.append("Z"); i += 1 }
                c == 'd' && next == null -> { sb.append("T"); i += 1 }
                c == 'b' && next == null -> { sb.append("P"); i += 1 }
                c == 'g' && next == null -> { sb.append("K"); i += 1 }
                else -> { sb.append(c.uppercaseChar()); i += 1 }
            }
        }
        return sb.toString()
    }

    private fun labelsOf(token: String, vocab: Map<Char, Int>, german: Boolean): IntArray {
        val ids = ArrayList<Int>()
        val source = if (german) germanPhonetic(token) else token
        for (ch in source) {
            val folded: String = when (ch) {
                'ä', 'Ä' -> "A"
                'ö', 'Ö', 'ø', 'Ø' -> "O"
                'ü', 'Ü' -> "U"
                'ß' -> "SS"
                'æ', 'Æ' -> "AE"
                'œ', 'Œ' -> "OE"
                '’', '‘', '`', '´' -> "'"
                else -> Normalizer.normalize(ch.toString(), Normalizer.Form.NFD)
            }
            for (c in folded) {
                val up = c.uppercaseChar()
                val id = vocab[up]
                if (id != null && up != '|') ids.add(id)
            }
        }
        return ids.toIntArray()
    }

    private fun loadVocab(): Map<Char, Int> {
        val map = HashMap<Char, Int>()
        val text = runCatching { vocabFile.takeIf { it.exists() }?.readText() }.getOrNull()
        if (text != null) {
            runCatching {
                val obj = JSONObject(text)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k.length == 1) map[k[0]] = obj.getInt(k)
                }
            }
        }
        if (map.size < 20) {
            map.clear()
            "|ETAONIHSRDLUMWCFGYPBVK'XJQZ".forEachIndexed { i, c -> map[c] = 4 + i }
        }
        return map
    }

    private fun runModel(env: OrtEnvironment, session: OrtSession, samples: FloatArray): List<FloatArray> {
        var mean = 0.0
        for (v in samples) mean += v
        mean /= samples.size
        var variance = 0.0
        for (v in samples) variance += (v - mean) * (v - mean)
        variance /= samples.size
        val inv = (1.0 / sqrt(variance + 1e-7)).toFloat()
        val norm = FloatArray(samples.size) { ((samples[it] - mean) * inv).toFloat() }

        val names = session.inputNames
        val inputName = if ("input_values" in names) "input_values" else names.first { it != "attention_mask" }
        val n = samples.size.toLong()
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(norm), longArrayOf(1, n)).use { tensor ->
            val inputs = HashMap<String, OnnxTensor>()
            inputs[inputName] = tensor
            var mask: OnnxTensor? = null
            if ("attention_mask" in names) {
                mask = OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(samples.size) { 1L }), longArrayOf(1, n))
                inputs["attention_mask"] = mask
            }
            try {
                session.run(inputs).use { result -> toLogProbs(result[0].value) }
            } finally {
                mask?.close()
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun toLogProbs(value: Any?): List<FloatArray> {
        val rows: Array<FloatArray> = when {
            value is Array<*> && value.isNotEmpty() && value[0] is Array<*> -> value[0] as Array<FloatArray>
            value is Array<*> && value.isNotEmpty() && value[0] is FloatArray -> value as Array<FloatArray>
            else -> error("Unerwartetes Ausgabeformat: ${value?.javaClass?.name}")
        }
        return rows.map { logits ->
            var maxV = Float.NEGATIVE_INFINITY
            for (v in logits) if (v > maxV) maxV = v
            var sum = 0.0
            for (v in logits) sum += exp((v - maxV).toDouble())
            val logSum = (ln(sum) + maxV).toFloat()
            FloatArray(logits.size) { logits[it] - logSum }
        }
    }

    private suspend fun loadAudio(song: Song): FloatArray {
        val uri = Uri.parse(song.contentUriString)
        val extractor = MediaExtractor()
        var tmp: File? = null
        try {
            val scheme = uri.scheme
            val remoteUrl: String? = when {
                scheme == "deezer" && uri.host == "track" -> {
                    val id = uri.pathSegments.firstOrNull()?.toLongOrNull() ?: error("Ungueltige Deezer-ID")
                    val attrs = deezerRepository.get().getStreamUrls(id)?.data?.attributes
                    attrs?.url ?: attrs?.url320 ?: attrs?.urlFlac ?: error("Keine Stream-URL von Deezer")
                }
                scheme == "http" || scheme == "https" -> uri.toString()
                else -> null
            }
            if (remoteUrl != null) {
                val dir = File(context.cacheDir, "ai_audio").also { it.mkdirs() }
                val file = File(dir, "tmp_${System.nanoTime()}.bin")
                tmp = file
                val client = okHttpClient.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()
                client.newCall(Request.Builder().url(remoteUrl).build()).execute().use { resp ->
                    if (!resp.isSuccessful) error("Audio-Download HTTP ${resp.code}")
                    var total = 0L
                    resp.body.byteStream().use { input ->
                        file.outputStream().use { output ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > MAX_AUDIO_BYTES) error("Audiodatei zu gross")
                                output.write(buf, 0, n)
                            }
                        }
                    }
                }
                extractor.setDataSource(file.path)
            } else {
                extractor.setDataSource(context, uri, null)
            }
            return AudioDecoder.decode(extractor)
        } finally {
            runCatching { extractor.release() }
            tmp?.delete()
        }
    }

    private val TARGET_RATE get() = AudioDecoder.TARGET_RATE

    companion object {
        private const val TAG = "WordAlignment"
        private const val MODEL_URL =
            "https://huggingface.co/onnx-community/wav2vec2-base-960h-ONNX/resolve/main/onnx/model_quantized.onnx"
        private const val VOCAB_URL =
            "https://huggingface.co/onnx-community/wav2vec2-base-960h-ONNX/resolve/main/vocab.json"
        private const val MIN_MODEL_BYTES = 20_000_000L
        private const val BLANK_ID = 0
        private const val SAMPLES_PER_FRAME = 320
        private const val FRAME_MS = 20
        private const val CHUNK_SAMPLES = 320_000 // 20 s, Vielfaches von 320
        private const val MIN_CHUNK_SAMPLES = 1_600
        private const val MAX_LINE_WINDOW_MS = 15_000
        private const val PRE_MS = 300
        private const val POST_MS = 250
        private const val RETRY_PRE_MS = 1_500
        private const val RETRY_POST_MS = 1_500
        private const val MIN_SCORE = -3f
        private const val MIN_SCORE_GLOBAL = -3.5f
        private const val MAX_GLOBAL_CELLS = 90_000_000L
        private const val MAX_CACHE_FILES = 300
        private const val MAX_QUEUE = 4
        private const val MAX_AUDIO_BYTES = 80L * 1024 * 1024
    }
}
