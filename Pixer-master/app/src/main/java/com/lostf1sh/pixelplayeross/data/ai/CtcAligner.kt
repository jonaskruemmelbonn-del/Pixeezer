package com.lostf1sh.pixelplayeross.data.ai

/**
 * CTC-Forced-Alignment per Viterbi: ordnet eine bekannte Zeichenfolge den Frames eines
 * CTC-Modells zu. Reine Kotlin-Logik ohne Android-Abhaengigkeit.
 */
object CtcAligner {

    class Result(
        /** Erster Frame je Label (relativ zum Fensteranfang). */
        val firstFrames: IntArray,
        /** Letzter Frame je Label (relativ zum Fensteranfang). */
        val lastFrames: IntArray,
        /** Mittlere Log-Wahrscheinlichkeit der Labels (0 = perfekt, kleiner = schlechter). */
        val score: Float
    )

    private const val NEG = -1e30f

    /**
     * @param emissions Log-Wahrscheinlichkeiten [Frame][Klasse]
     * @param from erster Frame (inklusive), @param to letzter Frame (exklusive)
     * @param labels Label-IDs ohne Blank
     * @return null, wenn die Zeichenfolge nicht in das Fenster passt
     */
    fun align(
        emissions: List<FloatArray>,
        from: Int,
        to: Int,
        labels: IntArray,
        blank: Int
    ): Result? {
        val frames = to - from
        val l = labels.size
        if (l == 0 || frames <= 0 || from < 0 || to > emissions.size) return null
        val states = 2 * l + 1
        if (frames < l) return null

        val ext = IntArray(states) { s -> if (s % 2 == 0) blank else labels[s / 2] }
        var prev = FloatArray(states) { NEG }
        var cur = FloatArray(states) { NEG }
        // 0 = bleiben, 1 = von s-1, 2 = von s-2
        val back = Array(frames) { ByteArray(states) }

        val first = emissions[from]
        prev[0] = first[blank]
        if (states > 1) prev[1] = first[ext[1]]

        for (t in 1 until frames) {
            val em = emissions[from + t]
            val bp = back[t]
            for (s in 0 until states) {
                var best = prev[s]
                var from0: Byte = 0
                if (s >= 1 && prev[s - 1] > best) {
                    best = prev[s - 1]; from0 = 1
                }
                if (s >= 2 && ext[s] != blank && ext[s] != ext[s - 2] && prev[s - 2] > best) {
                    best = prev[s - 2]; from0 = 2
                }
                cur[s] = if (best <= NEG / 2) NEG else best + em[ext[s]]
                bp[s] = from0
            }
            val tmp = prev; prev = cur; cur = tmp
        }

        var state = states - 1
        if (states >= 2 && prev[states - 2] > prev[states - 1]) state = states - 2
        if (prev[state] <= NEG / 2) return null

        val path = IntArray(frames)
        for (t in frames - 1 downTo 0) {
            path[t] = state
            if (t > 0) {
                when (back[t][state].toInt()) {
                    1 -> state -= 1
                    2 -> state -= 2
                }
            }
        }

        val firstFrames = IntArray(l) { -1 }
        val lastFrames = IntArray(l) { -1 }
        var scoreSum = 0f
        var scoreCount = 0
        for (t in 0 until frames) {
            val s = path[t]
            if (s % 2 == 1) {
                val idx = s / 2
                if (firstFrames[idx] < 0) firstFrames[idx] = t
                lastFrames[idx] = t
            }
        }
        for (i in 0 until l) {
            if (firstFrames[i] < 0) return null
            // Staerkster Frame des Labels bestimmt dessen Qualitaet.
            var peak = NEG
            for (t in firstFrames[i]..lastFrames[i]) {
                val v = emissions[from + t][labels[i]]
                if (v > peak) peak = v
            }
            scoreSum += peak
            scoreCount++
        }
        return Result(firstFrames, lastFrames, if (scoreCount == 0) NEG else scoreSum / scoreCount)
    }
}
