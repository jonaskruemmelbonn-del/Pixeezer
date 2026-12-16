package com.lostf1sh.pixelplayeross.utils

import com.lostf1sh.pixelplayeross.data.model.Lyrics
import com.lostf1sh.pixelplayeross.data.model.SyncedLine
import com.lostf1sh.pixelplayeross.data.model.SyncedWord

/**
 * Berechnet fuer zeilengenaue Songtexte geschaetzte Wortzeiten, damit auch diese Texte Wort fuer Wort
 * mitgefaerbt werden koennen. Die Zeit einer Zeile wird nach Silben und Buchstaben auf die Woerter
 * verteilt. Das ist eine Schaetzung, kein exaktes Timing.
 */
object AutoWordTiming {
    private const val MIN_LINE_MS = 500
    private const val MS_PER_LETTER = 200
    private const val BREATH_GAP_MS = 120
    private const val MAX_LINE_MS = 9_000

    private val vowelGroups = Regex("[aeiouyäöüàáâãåæèéêëìíîïòóôõøùúûœ]+", RegexOption.IGNORE_CASE)
    private val whitespace = Regex("\\s+")

    fun enrich(lyrics: Lyrics): Lyrics {
        val lines = lyrics.synced ?: return lyrics
        if (lines.isEmpty()) return lyrics
        // Schon wortgenaue Texte bleiben unveraendert.
        if (lines.any { !it.words.isNullOrEmpty() }) return lyrics
        return lyrics.copy(synced = enrichLines(lines))
    }

    fun enrichLines(lines: List<SyncedLine>): List<SyncedLine> {
        return lines.mapIndexed { index, line ->
            val nextTime = lines.getOrNull(index + 1)?.time
            enrichLine(line, nextTime)
        }
    }

    private fun enrichLine(line: SyncedLine, nextTime: Int?): SyncedLine {
        if (!line.words.isNullOrEmpty()) return line
        val text = line.line.trim()
        if (text.isEmpty() || text.none { it.isLetterOrDigit() }) return line

        val tokens = text.split(whitespace).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return line

        val letterCounts = tokens.map { token -> token.count { it.isLetterOrDigit() } }
        val totalLetters = letterCounts.sum().coerceAtLeast(1)

        // Verfuegbare Zeit bis zur naechsten Zeile (mit kleiner Atempause).
        val available = if (nextTime != null && nextTime > line.time) {
            val gap = nextTime - line.time
            (gap - if (gap > 1_500) BREATH_GAP_MS else 40).coerceAtLeast(MIN_LINE_MS / 2)
        } else {
            MAX_LINE_MS
        }
        // Bei langen Pausen nicht ueber die ganze Pause dehnen.
        val wanted = (totalLetters * MS_PER_LETTER).coerceAtLeast(MIN_LINE_MS)
        val duration = minOf(available, wanted, MAX_LINE_MS).coerceAtLeast(1)

        val weights = tokens.mapIndexed { i, token -> weightOf(token, letterCounts[i]) }
        val totalWeight = weights.sum().coerceAtLeast(0.0001)

        var cumulative = 0.0
        val words = tokens.mapIndexed { i, token ->
            val time = line.time + (duration * (cumulative / totalWeight)).toInt()
            cumulative += weights[i]
            SyncedWord(time = time, word = token, startsNewWord = true)
        }
        return line.copy(words = words, wordsEndTime = line.time + duration)
    }

    private fun weightOf(token: String, letters: Int): Double {
        if (letters == 0) return 0.3
        val cjk = token.count { it in '\u3040'..'\u30FF' || it in '\u4E00'..'\u9FFF' || it in '\uAC00'..'\uD7A3' }
        if (cjk > 0) return cjk * 1.0 + (letters - cjk).coerceAtLeast(0) * 0.25
        val syllables = vowelGroups.findAll(token).count().coerceAtLeast(1)
        return syllables * 1.0 + letters * 0.25
    }
}
