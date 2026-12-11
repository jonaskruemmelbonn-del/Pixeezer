package com.lostf1sh.pixelplayeross.utils

import android.util.Xml
import com.lostf1sh.pixelplayeross.data.model.Lyrics
import com.lostf1sh.pixelplayeross.data.model.SyncedLine
import com.lostf1sh.pixelplayeross.data.model.SyncedWord
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import kotlin.math.roundToLong

/**
 * Parses TTML (Apple Music style, as served by Better Lyrics) into [Lyrics].
 *
 * - Spans with their own timing become [SyncedWord]s (syllables of one word are glued together).
 * - Line-timed TTML (no timed spans) becomes plain synced lines.
 * - Background vocals, translations and transliterations are skipped for now.
 */
object TtmlLyricsParser {

    private val SKIPPED_ROLES = setOf("x-bg", "x-translation", "x-roman")
    private val OFFSET_TIME = Regex("""^(\d+(?:\.\d+)?)(ms|h|m|s)$""")
    private val WHITESPACE = Regex("""\s+""")

    fun parse(ttml: String): Lyrics? {
        if (ttml.isBlank()) return null
        return try {
            parseDocument(ttml)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Converts a TTML document into enhanced LRC text
     * (`[mm:ss.mmm]<mm:ss.mmm>word <mm:ss.mmm>word`), which [LyricsUtils.parseLyrics] understands.
     * Returns null if the document contains no usable lines.
     */
    fun parseToEnhancedLrc(ttml: String): String? {
        val synced = parse(ttml)?.synced?.takeIf { it.isNotEmpty() } ?: return null
        return synced.joinToString("\n") { line ->
            val words = line.words
            val body = if (words.isNullOrEmpty()) {
                line.line
            } else {
                buildString {
                    words.forEachIndexed { index, word ->
                        if (index > 0 && word.startsNewWord) append(' ')
                        append('<').append(formatLrcTime(word.time)).append('>').append(word.word)
                    }
                }
            }
            "[${formatLrcTime(line.time)}]$body"
        }
    }

    private fun formatLrcTime(timeMs: Int): String {
        val total = timeMs.coerceAtLeast(0)
        val minutes = total / 60_000
        val seconds = (total / 1_000) % 60
        val millis = total % 1_000
        return "%02d:%02d.%03d".format(minutes, seconds, millis)
    }

    private fun parseDocument(ttml: String): Lyrics? {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(ttml))

        val lines = mutableListOf<SyncedLine>()

        var inLine = false
        var lineBegin: Long? = null
        var words = mutableListOf<SyncedWord>()
        var looseText = StringBuilder()
        var pendingSpace = true
        val spanBegins = ArrayList<Long?>() // begin times of the currently open <span>s
        var skipDepth = 0 // > 0 while inside a skipped role span

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name.substringAfter(':')) {
                    "p" -> {
                        inLine = true
                        lineBegin = parseTtmlTimeMs(parser.attr("begin"))
                        words = mutableListOf()
                        looseText = StringBuilder()
                        pendingSpace = true
                        spanBegins.clear()
                        skipDepth = 0
                    }

                    "span" -> if (inLine) {
                        val skipped = parser.attr("role")?.let { it in SKIPPED_ROLES } == true
                        if (skipDepth > 0 || skipped) {
                            skipDepth++
                        } else {
                            spanBegins.add(parseTtmlTimeMs(parser.attr("begin")))
                        }
                    }

                    "br" -> if (inLine && skipDepth == 0) {
                        pendingSpace = true
                    }
                }

                XmlPullParser.TEXT -> if (inLine && skipDepth == 0) {
                    val raw = parser.text ?: ""
                    val begin = spanBegins.lastOrNull { it != null }
                    if (begin != null) {
                        val trimmed = raw.trim()
                        if (trimmed.isEmpty()) {
                            pendingSpace = true
                        } else {
                            val startsNewWord = words.isEmpty() || pendingSpace || raw.first().isWhitespace()
                            words.add(SyncedWord(time = begin.toInt(), word = trimmed, startsNewWord = startsNewWord))
                            pendingSpace = raw.last().isWhitespace()
                        }
                    } else if (raw.isBlank()) {
                        pendingSpace = true
                    } else {
                        looseText.append(raw)
                    }
                }

                XmlPullParser.END_TAG -> when (parser.name.substringAfter(':')) {
                    "span" -> if (inLine) {
                        if (skipDepth > 0) {
                            skipDepth--
                        } else if (spanBegins.isNotEmpty()) {
                            spanBegins.removeAt(spanBegins.lastIndex)
                        }
                    }

                    "p" -> if (inLine) {
                        buildLine(lineBegin, words, looseText)?.let(lines::add)
                        inLine = false
                    }
                }
            }
            event = parser.next()
        }

        if (lines.isEmpty()) return null
        val sorted = lines.sortedBy { it.time }
        return Lyrics(
            plain = sorted.map { it.line },
            synced = sorted,
            areFromRemote = true
        )
    }

    private fun buildLine(lineBegin: Long?, words: List<SyncedWord>, looseText: CharSequence): SyncedLine? {
        if (words.isNotEmpty()) {
            // Word times must never go backwards, otherwise highlighting would jump.
            var previous = Int.MIN_VALUE
            val fixed = words.map { word ->
                val time = maxOf(word.time, previous)
                previous = time
                if (time == word.time) word else word.copy(time = time)
            }
            val text = buildString {
                fixed.forEachIndexed { index, word ->
                    if (index > 0 && word.startsNewWord) append(' ')
                    append(word.word)
                }
            }
            if (text.isBlank()) return null
            val start = minOf(lineBegin?.toInt() ?: fixed.first().time, fixed.first().time)
            return SyncedLine(time = start, line = text, words = fixed)
        }

        val text = looseText.toString().replace(WHITESPACE, " ").trim()
        val begin = lineBegin ?: return null
        if (text.isEmpty()) return null
        return SyncedLine(time = begin.toInt(), line = text, words = null)
    }

    /**
     * TTML time expressions: clock time ("1:02.345", "00:01:02.345", "62.345")
     * or offset time ("62.345s", "500ms", "1m").
     */
    internal fun parseTtmlTimeMs(raw: String?): Long? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null

        OFFSET_TIME.matchEntire(value)?.let { match ->
            val number = match.groupValues[1].toDoubleOrNull() ?: return null
            val factor = when (match.groupValues[2]) {
                "h" -> 3_600_000.0
                "m" -> 60_000.0
                "s" -> 1_000.0
                else -> 1.0
            }
            return (number * factor).roundToLong()
        }

        val parts = value.split(':')
        if (parts.size > 3) return null
        val seconds = parts.last().toDoubleOrNull() ?: return null
        var total = seconds * 1_000.0
        if (parts.size >= 2) total += (parts[parts.size - 2].toLongOrNull() ?: return null) * 60_000.0
        if (parts.size == 3) total += (parts[0].toLongOrNull() ?: return null) * 3_600_000.0
        return total.roundToLong()
    }

    private fun XmlPullParser.attr(name: String): String? {
        for (index in 0 until attributeCount) {
            val attributeName = getAttributeName(index)
            if (attributeName == name || attributeName.substringAfter(':') == name) {
                return getAttributeValue(index)
            }
        }
        return null
    }
}
