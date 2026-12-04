package com.autorecorder.app.asr

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Decodes ADTS `.aac` audio files to bounded 16 kHz mono PCM `FloatArray` chunks (~20–25 seconds)
 * so peak attention/decoder memory stays small even for 10–30 minute recordings.
 */
object PcmDecoderChunker {

    const val TARGET_SAMPLE_RATE = 16_000
    const val DEFAULT_SOFT_SPLIT_SAMPLES = 20 * TARGET_SAMPLE_RATE
    const val DEFAULT_HARD_MAX_SAMPLES = 25 * TARGET_SAMPLE_RATE
    private const val SILENCE_WINDOW_SAMPLES = 800 // 50 ms at 16 kHz
    private const val QUIET_RMS_THRESHOLD = 0.015f
    private const val CODEC_TIMEOUT_US = 10_000L

    fun streamDecodeAacTo16kChunks(
        filePath: String,
        onChunk: (FloatArray) -> Unit
    ) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val accumulator = PcmChunkAccumulator()

        try {
            extractor.setDataSource(filePath)
            var audioTrackIdx = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    trackFormat = fmt
                    break
                }
            }
            require(audioTrackIdx >= 0 && trackFormat != null) {
                "音频文件中未找到有效音轨"
            }

            extractor.selectTrack(audioTrackIdx)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)!!
            var outputSampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                TARGET_SAMPLE_RATE
            }
            var outputChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            } else {
                1
            }

            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(trackFormat, null, null, 0)
            decoder.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var monoScratch = FloatArray(4096)

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(
                                    inIdx,
                                    0,
                                    sampleSize,
                                    extractor.sampleTime.coerceAtLeast(0L),
                                    0
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFmt = decoder.outputFormat
                        if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            outputSampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            outputChannels = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                    }
                    outIdx >= 0 -> {
                        try {
                            if (bufferInfo.size > 0) {
                                val outBuf = decoder.getOutputBuffer(outIdx)
                                if (outBuf != null) {
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    val shortBuf = outBuf.slice()
                                        .order(ByteOrder.LITTLE_ENDIAN)
                                        .asShortBuffer()
                                    val totalShorts = shortBuf.remaining()
                                    val frameCount = totalShorts / outputChannels
                                    if (frameCount > 0) {
                                        if (monoScratch.size < frameCount) {
                                            monoScratch = FloatArray(frameCount)
                                        }
                                        if (outputChannels == 1) {
                                            for (i in 0 until frameCount) {
                                                monoScratch[i] = shortBuf.get() / 32768.0f
                                            }
                                        } else {
                                            for (i in 0 until frameCount) {
                                                var sum = 0f
                                                for (c in 0 until outputChannels) {
                                                    sum += shortBuf.get() / 32768.0f
                                                }
                                                monoScratch[i] = sum / outputChannels
                                            }
                                        }

                                        val normalized = if (outputSampleRate == TARGET_SAMPLE_RATE) {
                                            monoScratch.copyOf(frameCount)
                                        } else {
                                            resampleLinearTo16k(monoScratch, frameCount, outputSampleRate)
                                        }
                                        accumulator.append(normalized, onChunk)
                                    }
                                }
                            }
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                        } finally {
                            decoder.releaseOutputBuffer(outIdx, false)
                        }
                    }
                }
            }

            accumulator.flush(onChunk)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /**
     * Pure linear resampler converting mono PCM at [srcSampleRate] into 16 kHz.
     */
    fun resampleLinearTo16k(
        input: FloatArray,
        inputLength: Int = input.size,
        srcSampleRate: Int
    ): FloatArray {
        if (inputLength <= 0) return FloatArray(0)
        if (srcSampleRate == TARGET_SAMPLE_RATE || srcSampleRate <= 0) {
            return input.copyOf(inputLength)
        }
        val outLength = ((inputLength.toLong() * TARGET_SAMPLE_RATE) / srcSampleRate)
            .toInt()
            .coerceAtLeast(1)
        val out = FloatArray(outLength)
        val ratio = srcSampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
        for (i in 0 until outLength) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, inputLength - 1)
            val idx1 = min(idx0 + 1, inputLength - 1)
            val frac = (srcPos - idx0).toFloat()
            out[i] = input[idx0] + (input[idx1] - input[idx0]) * frac
        }
        return out
    }

    /**
     * Accumulates 16 kHz PCM samples and emits bounded segments (~20–25 s), preferring quiet pauses
     * inside `[softSplitSamples, hardMaxSamples]` to avoid slicing words mid-syllable.
     */
    class PcmChunkAccumulator(
        private val softSplitSamples: Int = DEFAULT_SOFT_SPLIT_SAMPLES,
        private val hardMaxSamples: Int = DEFAULT_HARD_MAX_SAMPLES
    ) {
        private var buffer = FloatArray(hardMaxSamples + TARGET_SAMPLE_RATE * 2)
        private var size = 0

        fun append(samples: FloatArray, onChunk: (FloatArray) -> Unit) {
            if (samples.isEmpty()) return
            var cursor = 0
            while (cursor < samples.size) {
                val room = buffer.size - size
                if (room == 0) {
                    emitChunkAtBestPause(onChunk)
                    continue
                }
                val copyLen = min(samples.size - cursor, room)
                System.arraycopy(samples, cursor, buffer, size, copyLen)
                size += copyLen
                cursor += copyLen

                while (size >= hardMaxSamples) {
                    emitChunkAtBestPause(onChunk)
                }
            }
        }

        fun flush(onChunk: (FloatArray) -> Unit) {
            if (size <= 0) return
            onChunk(buffer.copyOf(size))
            size = 0
        }

        private fun emitChunkAtBestPause(onChunk: (FloatArray) -> Unit) {
            val searchStart = softSplitSamples.coerceAtMost(size)
            val searchEnd = min(hardMaxSamples, size)
            var splitPos = searchEnd

            if (searchEnd - searchStart >= SILENCE_WINDOW_SAMPLES) {
                var bestRms = Float.MAX_VALUE
                var bestPos = searchEnd
                var pos = searchStart
                while (pos + SILENCE_WINDOW_SAMPLES <= searchEnd) {
                    var sumSq = 0.0
                    for (j in pos until pos + SILENCE_WINDOW_SAMPLES) {
                        val s = buffer[j].toDouble()
                        sumSq += s * s
                    }
                    val rms = sqrt(sumSq / SILENCE_WINDOW_SAMPLES).toFloat()
                    if (rms < bestRms) {
                        bestRms = rms
                        bestPos = pos + SILENCE_WINDOW_SAMPLES / 2
                        if (rms <= QUIET_RMS_THRESHOLD) break
                    }
                    pos += SILENCE_WINDOW_SAMPLES / 2
                }
                splitPos = bestPos
            }

            if (splitPos <= 0) splitPos = min(hardMaxSamples, size)
            onChunk(buffer.copyOf(splitPos))

            val remaining = size - splitPos
            if (remaining > 0) {
                System.arraycopy(buffer, splitPos, buffer, 0, remaining)
            }
            size = remaining
        }
    }

    /**
     * Joins chunk transcriptions cleanly into a readable paragraph.
     */
    fun joinChunkTranscripts(chunks: List<String>): String {
        val cleaned = chunks.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return ""
        val sb = StringBuilder()
        for ((index, part) in cleaned.withIndex()) {
            if (index > 0) {
                val prevLast = sb.last()
                val nextFirst = part.first()
                if (prevLast.isLetterOrDigit() && nextFirst.isLetterOrDigit() &&
                    prevLast.code < 128 && nextFirst.code < 128
                ) {
                    sb.append(' ')
                }
            }
            sb.append(part)
        }
        return sb.toString()
    }
}
