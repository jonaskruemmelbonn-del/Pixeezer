package com.lostf1sh.pixelplayeross.data.ai

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.nio.ByteOrder

/**
 * Dekodiert eine Audiodatei per MediaCodec zu 16-kHz-Mono-Float-Samples (Bereich -1..1).
 */
object AudioDecoder {
    const val TARGET_RATE = 16_000

    private class FloatBuilder(initial: Int = 1 shl 20) {
        var data = FloatArray(initial)
        var size = 0
        fun add(v: Float) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = v
        }
        fun toArray(): FloatArray = data.copyOf(size)
    }

    /** Der Extractor muss bereits eine Datenquelle haben. Wird hier nicht freigegeben. */
    fun decode(extractor: MediaExtractor, maxSeconds: Int = 600): FloatArray {
        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                trackIndex = i
                format = f
                break
            }
        }
        if (trackIndex < 0 || format == null) error("Keine Audiospur gefunden")
        extractor.selectTrack(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: error("Unbekanntes Audioformat")

        val codec = MediaCodec.createDecoderByType(mime)
        val out = FloatBuilder()
        try {
            codec.configure(format, null, null, 0)
            codec.start()

            var inRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            var floatPcm = false

            var step = inRate.toDouble() / TARGET_RATE
            var pos = 0.0
            var acc = 0.0
            var n = 0

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val maxOut = TARGET_RATE * maxSeconds

            while (!outputDone && out.size < maxOut) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) inRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        floatPcm = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                        step = inRate.toDouble() / TARGET_RATE
                    }
                    outIdx >= 0 -> {
                        val buf = codec.getOutputBuffer(outIdx)
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val ordered = buf.order(ByteOrder.nativeOrder())
                            if (floatPcm) {
                                val fb = ordered.asFloatBuffer()
                                while (fb.remaining() >= channels) {
                                    var sum = 0f
                                    for (c in 0 until channels) sum += fb.get()
                                    acc += sum / channels; n++; pos += 1.0
                                    if (pos >= step) {
                                        out.add((acc / n).toFloat()); acc = 0.0; n = 0; pos -= step
                                    }
                                }
                            } else {
                                val sb = ordered.asShortBuffer()
                                while (sb.remaining() >= channels) {
                                    var sum = 0
                                    for (c in 0 until channels) sum += sb.get().toInt()
                                    acc += sum / (32768.0 * channels); n++; pos += 1.0
                                    if (pos >= step) {
                                        out.add((acc / n).toFloat()); acc = 0.0; n = 0; pos -= step
                                    }
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        return out.toArray()
    }
}
