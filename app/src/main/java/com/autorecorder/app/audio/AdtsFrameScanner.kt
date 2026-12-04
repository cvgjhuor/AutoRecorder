package com.autorecorder.app.audio

import java.io.File
import java.io.RandomAccessFile

/**
 * Exact frame-level scan summary of a raw ADTS `.aac` stream.
 */
data class AdtsScanResult(
    val validFrameCount: Int,
    val validByteCount: Long,
    val durationMs: Long,
    val sampleRateHz: Int,
    val hasTrailingPartialBytes: Boolean
)

/**
 * Scans ADTS `.aac` streams/files frame-by-frame to calculate accurate playback duration
 * even when files were abruptly truncated due to 0% sudden power loss.
 */
object AdtsFrameScanner {

    /**
     * Scans a file sequentially using fixed memory (without loading the full file into heap).
     */
    fun scanFile(file: File, fallbackSampleRateHz: Int = 16_000): AdtsScanResult {
        if (!file.exists() || !file.isFile) {
            return AdtsScanResult(0, 0L, 0L, fallbackSampleRateHz, false)
        }
        val totalLen = file.length()
        if (totalLen < AdtsHeaderCodec.ADTS_HEADER_SIZE) {
            return AdtsScanResult(0, 0L, 0L, fallbackSampleRateHz, totalLen > 0L)
        }

        RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(AdtsHeaderCodec.ADTS_HEADER_SIZE)
            val nextPrefix = ByteArray(2)
            var pos = 0L
            var validFrames = 0
            var validBytes = 0L
            var detectedSampleRate = fallbackSampleRateHz

            while (pos + AdtsHeaderCodec.ADTS_HEADER_SIZE <= totalLen) {
                raf.seek(pos)
                val readHeader = raf.read(header)
                if (readHeader < AdtsHeaderCodec.ADTS_HEADER_SIZE) break

                val parsed = parseHeader(header)
                if (parsed == null) {
                    pos++
                    continue
                }

                val frameLen = parsed.frameLength
                if (pos + frameLen > totalLen) {
                    // Truncated trailing frame caused by sudden power loss.
                    break
                }

                // Confirm either exact EOF or another valid ADTS sync header immediately following.
                val nextPos = pos + frameLen
                if (nextPos + 2 <= totalLen) {
                    raf.seek(nextPos)
                    val nextRead = raf.read(nextPrefix)
                    if (nextRead == 2 && !isValidSyncPrefix(nextPrefix[0], nextPrefix[1])) {
                        pos++
                        continue
                    }
                }

                if (validFrames == 0 && parsed.sampleRateHz > 0) {
                    detectedSampleRate = parsed.sampleRateHz
                }
                validFrames++
                validBytes += frameLen
                pos = nextPos
            }

            val durationMs = computeDurationMs(validFrames, detectedSampleRate)
            return AdtsScanResult(
                validFrameCount = validFrames,
                validByteCount = validBytes,
                durationMs = durationMs,
                sampleRateHz = detectedSampleRate,
                hasTrailingPartialBytes = validBytes < totalLen
            )
        }
    }

    /**
     * Scans an in-memory ADTS byte array (pure JVM helper for unit tests and small buffers).
     */
    fun scanBytes(
        data: ByteArray,
        length: Int = data.size,
        fallbackSampleRateHz: Int = 16_000
    ): AdtsScanResult {
        require(length in 0..data.size) { "Invalid length=$length for size=${data.size}" }
        if (length < AdtsHeaderCodec.ADTS_HEADER_SIZE) {
            return AdtsScanResult(0, 0L, 0L, fallbackSampleRateHz, length > 0)
        }

        val header = ByteArray(AdtsHeaderCodec.ADTS_HEADER_SIZE)
        var pos = 0
        var validFrames = 0
        var validBytes = 0L
        var detectedSampleRate = fallbackSampleRateHz

        while (pos + AdtsHeaderCodec.ADTS_HEADER_SIZE <= length) {
            System.arraycopy(data, pos, header, 0, AdtsHeaderCodec.ADTS_HEADER_SIZE)
            val parsed = parseHeader(header)
            if (parsed == null) {
                pos++
                continue
            }

            val frameLen = parsed.frameLength
            if (pos + frameLen > length) {
                break
            }

            val nextPos = pos + frameLen
            if (nextPos + 2 <= length && !isValidSyncPrefix(data[nextPos], data[nextPos + 1])) {
                pos++
                continue
            }

            if (validFrames == 0 && parsed.sampleRateHz > 0) {
                detectedSampleRate = parsed.sampleRateHz
            }
            validFrames++
            validBytes += frameLen
            pos = nextPos
        }

        val durationMs = computeDurationMs(validFrames, detectedSampleRate)
        return AdtsScanResult(
            validFrameCount = validFrames,
            validByteCount = validBytes,
            durationMs = durationMs,
            sampleRateHz = detectedSampleRate,
            hasTrailingPartialBytes = validBytes < length.toLong()
        )
    }

    private data class ParsedAdtsHeader(
        val frameLength: Int,
        val sampleRateHz: Int
    )

    private fun parseHeader(header: ByteArray): ParsedAdtsHeader? {
        if (!isValidSyncPrefix(header[0], header[1])) return null

        val freqIdx = (header[2].toInt() ushr 2) and 0x0F
        val sampleRate = SAMPLE_RATE_TABLE.getOrElse(freqIdx) { -1 }
        if (sampleRate <= 0) return null

        val frameLen = ((header[3].toInt() and 0x03) shl 11) or
            ((header[4].toInt() and 0xFF) shl 3) or
            ((header[5].toInt() and 0xE0) ushr 5)

        val minHeaderSize = if ((header[1].toInt() and 0x01) == 1) 7 else 9
        if (frameLen < minHeaderSize) return null

        return ParsedAdtsHeader(frameLength = frameLen, sampleRateHz = sampleRate)
    }

    private fun isValidSyncPrefix(b0: Byte, b1: Byte): Boolean {
        val u0 = b0.toInt() and 0xFF
        val u1 = b1.toInt() and 0xFF
        // Syncword 0xFFF (12 bits) and Layer == 00 (bits 2..1 of b1 == 0)
        return u0 == 0xFF && (u1 and 0xF6) == 0xF0
    }

    private fun computeDurationMs(validFrames: Int, sampleRateHz: Int): Long {
        if (validFrames <= 0 || sampleRateHz <= 0) return 0L
        return validFrames.toLong() * AdtsHeaderCodec.SAMPLES_PER_AAC_FRAME * 1_000L / sampleRateHz
    }

    private val SAMPLE_RATE_TABLE = intArrayOf(
        96_000, 88_200, 64_000, 48_000, 44_100, 32_000,
        24_000, 22_050, 16_000, 12_000, 11_025, 8_000,
        7_350, -1, -1, -1
    )
}
