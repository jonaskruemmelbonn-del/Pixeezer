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
        opts.setIntraOpNumThreads(min(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(1)))
        return env.createSession(modelFile.path, opts)
    }

    // ------------------------------------------------------------ Schnittstelle

    /**
     * Setzt vorhandene KI-Wortzeiten ein. Fehlen sie und ist die Funktion samt Modell bereit,
     * wird die Berechnung im Hintergrund gestartet (mit [enqueue]).
     */
    suspend fun enhance(song: Song, lyrics: Lyrics, enqueue: Boolean): Lyrics {
        val lines = lyrics.synced
        if (lines.isNullOrEmpty()) return lyrics
        // Anbieter mit echten Wortzeiten (ohne geschaetztes Ende) bleiben unveraendert.
        if (lines.any { !it.words.isNullOrEmpty() && it.wordsEndTime == null }) return lyrics
        val enabled = runCatching { userPreferencesRepository.aiWordAlignmentEnabledFlow.first() }.getOrDefault(false)
        if (!enabled) return lyrics

        val file = cacheFile(song, lines)
        if (file.exists()) {
            readCache(file)?.let { return applyAligned(lyrics, it) }
        }
        if (enqueue && modelStatus.value.installed) enqueueJob(song, lines, file)
        return lyrics
    }

    private fun cacheFile(song: Song, lines: List<SyncedLine>): File {
        val hash = lines.joinToString("\n") { "${it.time}|${it.line}" }.hashCode().toUInt().toString(16)
        val safeId = song.id.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(timingDir, "${safeId}_$hash.json")
    }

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
        file.writeText(JSONObject().put("v", 1).put("lines", arr).toString())
        timingDir.listFiles()?.sortedBy { it.lastModified() }?.let { files ->
            if (files.size > MAX_CACHE_FILES) files.take(files.size - MAX_CACHE_FILES).forEach { it.delete() }
        }
    }

    private fun applyAligned(lyrics: Lyrics, aligned: List<AlignedLine>): Lyrics {
        val lines = lyrics.synced ?: return lyrics
        val byIndex = aligned.associateBy { it.index }
        val newLines = lines.mapIndexed { index, line ->
            val a = byIndex[index] ?: return@mapIndexed line
            val tokens = tokensOf(line.line)
            if (tokens.size != a.times.size) return@mapIndexed line
            line.copy(
                words = tokens.mapIndexed { i, token -> SyncedWord(time = a.times[i], word = token, startsNewWord = true) },
                wordsEndTime = a.endTime
            )
        }
        return lyrics.copy(synced = newLines)
    }

    // ------------------------------------------------------------------ Job

    private fun enqueueJob(song: Song, lines: List<SyncedLine>, file: File) {
        val key = file.name
        if (failedThisSession.contains(key)) return
        if (inFlight.size >= MAX_QUEUE) return
        if (!inFlight.add(key)) return
        scope.launch {
            try {
                jobLimiter.withPermit {
                    runJob(song, lines, file)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "KI-Wortzeiten fehlgeschlagen", e)
                failedThisSession.add(key)
                _report.value = "Fehler bei \"${song.title}\": ${e.javaClass.simpleName}: ${e.message}"
            } finally {
                inFlight.remove(key)
                _activity.value = null
            }
        }
    }

    private suspend fun runJob(song: Song, lines: List<SyncedLine>, cacheFile: File) {
        val t0 = System.currentTimeMillis()
        _activity.value = "Audio laden: ${song.title}"
        val audio = withContext(Dispatchers.IO) { loadAudio(song) }
        val tAudio = System.currentTimeMillis()
        if (audio.size < TARGET_RATE * 5) error("Audio zu kurz oder nicht lesbar (${audio.size} Samples)")

        val vocab = loadVocab()
        val env = OrtEnvironment.getEnvironment()
        val emissions = ArrayList<FloatArray>(audio.size / SAMPLES_PER_FRAME + 4)
        withContext(Dispatchers.Default) {
            createSession(env).use { session ->
                var offset = 0
                while (offset < audio.size) {
                    ensureActive()
                    _activity.value = "KI analysiert: ${song.title} (${(offset * 100L / audio.size).toInt()} %)"
                    val end = min(audio.size, offset + CHUNK_SAMPLES)
                    val chunk = audio.copyOfRange(offset, end)
                    if (chunk.size >= MIN_CHUNK_SAMPLES) {
                        val frames = runModel(env, session, chunk)
                        // Jedes Fenster ist ein Vielfaches von 320 Samples, daher stimmen die Frame-Positionen.
                        val expected = offset / SAMPLES_PER_FRAME
                        while (emissions.size < expected) emissions.add(blankFrame(frames.firstOrNull()?.size ?: 32))
                        emissions.addAll(frames)
                    }
                    offset = end
                }
            }
        }
        val tModel = System.currentTimeMillis()
        if (emissions.isEmpty()) error("Modell lieferte keine Ausgabe")
        val classes = emissions[0].size
        if (BLANK_ID >= classes || vocab.values.any { it >= classes }) {
            error("Vokabular passt nicht zum Modell (Klassen=$classes)")
        }

        _activity.value = "Wortzeiten berechnen: ${song.title}"
        val aligned = ArrayList<AlignedLine>()
        var scoreSum = 0f
        var textLines = 0
        lines.forEachIndexed { index, line ->
            val tokens = tokensOf(line.line)
            if (tokens.isEmpty() || line.line.none { it.isLetter() }) return@forEachIndexed
            textLines++
            val next = lines.getOrNull(index + 1)?.time
            val result = alignLine(emissions, vocab, index, line, tokens, next) ?: return@forEachIndexed
            aligned.add(result.first)
            scoreSum += result.second
        }
        writeCache(cacheFile, aligned)
        val avg = if (aligned.isEmpty()) 0f else scoreSum / aligned.size
        _report.value = "Zuletzt: \"${song.title}\" - ${aligned.size} von $textLines Zeilen ausgerichtet, " +
            "mittlerer Score ${"%.2f".format(avg)} (0 = perfekt). " +
            "Dauer: Audio ${(tAudio - t0) / 1000} s, Modell ${(tModel - tAudio) / 1000} s, " +
            "Ausrichtung ${(System.currentTimeMillis() - tModel) / 1000} s."
        _completed.tryEmit(song.id)
    }

    private fun blankFrame(size: Int): FloatArray = FloatArray(size) { if (it == BLANK_ID) 0f else -20f }

    private fun alignLine(
        emissions: List<FloatArray>,
        vocab: Map<Char, Int>,
        index: Int,
        line: SyncedLine,
        tokens: List<String>,
        nextTime: Int?
    ): Pair<AlignedLine, Float>? {
        val tokenLabels = tokens.map { labelsOf(it, vocab) }
        val usable = tokenLabels.count { it.isNotEmpty() }
        if (usable == 0) return null
        val delimiter = vocab['|']

        val labels = ArrayList<Int>()
        val firstLabelOfToken = IntArray(tokens.size) { -1 }
        val lastLabelOfToken = IntArray(tokens.size) { -1 }
        var wroteAny = false
        tokenLabels.forEachIndexed { i, ids ->
            if (ids.isEmpty()) return@forEachIndexed
            if (wroteAny && delimiter != null) labels.add(delimiter)
            firstLabelOfToken[i] = labels.size
            ids.forEach { labels.add(it) }
            lastLabelOfToken[i] = labels.size - 1
            wroteAny = true
        }
        if (labels.size < 2) return null

        val start = line.time
        val windowEndMs = min(nextTime ?: (start + 10_000), start + MAX_LINE_WINDOW_MS) + 250
        val fromFrame = max(0, (start - 300) / FRAME_MS)
        val toFrame = min(emissions.size, windowEndMs / FRAME_MS + 1)
        if (toFrame - fromFrame < labels.size + 2) return null

        val result = CtcAligner.align(emissions, fromFrame, toFrame, labels.toIntArray(), BLANK_ID) ?: return null
        if (result.score < MIN_SCORE) return null

        val times = IntArray(tokens.size) { -1 }
        for (i in tokens.indices) {
            val first = firstLabelOfToken[i]
            if (first >= 0) {
                times[i] = (fromFrame + result.firstFrames[first]) * FRAME_MS - FRAME_MS
            }
        }
        // Woerter ohne erkennbare Buchstaben bekommen die Zeit des Vorgaengers.
        var last = start
        for (i in times.indices) {
            if (times[i] < 0) times[i] = last
            times[i] = max(times[i], last)
            if (i == 0) times[i] = max(times[i], start)
            last = times[i]
        }
        // Streng aufsteigend machen, damit die Faerbung keine Spruenge bekommt.
        for (i in 1 until times.size) if (times[i] <= times[i - 1]) times[i] = times[i - 1] + 1

        val lastToken = lastLabelOfToken.last { it >= 0 }
        val lastCharEnd = (fromFrame + result.lastFrames[lastToken] + 1) * FRAME_MS
        val lastWordStart = times.last()
        val limit = (nextTime ?: Int.MAX_VALUE) - 40
        var end = lastCharEnd + 350
        if (end > limit) end = limit
        if (end < lastWordStart + 200) end = lastWordStart + 200
        return Pair(AlignedLine(index, times, end), result.score)
    }

    // ------------------------------------------------------------ Hilfsfunktionen

    private fun tokensOf(text: String): List<String> =
        text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }

    private fun labelsOf(token: String, vocab: Map<Char, Int>): IntArray {
        val ids = ArrayList<Int>()
        for (ch in token) {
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
        private const val MIN_SCORE = -6f
        private const val MAX_CACHE_FILES = 300
        private const val MAX_QUEUE = 4
        private const val MAX_AUDIO_BYTES = 80L * 1024 * 1024
    }
}
