package com.autorecorder.app.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.min

/**
 * Completed or rolled-over audio segment metadata emitted when an `.aac` file closes.
 */
data class EncodedSegmentSummary(
    val file: File?,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val durationMs: Long,
    val fileSizeBytes: Long,
    val peakAmplitude: Int,
    val sampleRateHz: Int
)

/**
 * Abstraction for segment encoding & rolling file output so [VadStateMachine] can be
 * thoroughly tested on JVM without hardware `MediaCodec`.
 */
interface PcmSegmentSink {
    fun beginSegment(startTimeMs: Long)

    fun encodePcm(samples: ShortArray, offset: Int, length: Int)

    fun rotateSegment(splitTimeMs: Long, peakAmplitude: Int): EncodedSegmentSummary

    fun finishSegment(endTimeMs: Long, peakAmplitude: Int): EncodedSegmentSummary

    fun abortSegment()
}

/**
 * Hardware-accelerated AAC-LC streaming encoder writing self-contained 7-byte MPEG-4 ADTS frames.
 *
 * Key engineering invariants:
 * - Splits large PCM batches (such as the 64 KB pre-roll drain) to fit `MediaCodec` input buffer capacities.
 * - Computes `presentationTimeUs` monotonically from cumulative submitted samples (never wall clock).
 * - Drains output synchronously around input submission and signals `BUFFER_FLAG_END_OF_STREAM` on close.
 * - Rolls over 10-minute files cleanly at ADTS frame boundaries without tearing down `MediaCodec`.
 */
class AdtsAacEncoder(
    private val profile: SampleRateProfile,
    private val segmentFileProvider: (startTimeMs: Long) -> File,
    private val onActiveFileChanged: (String?) -> Unit = {}
) : PcmSegmentSink {

    private var codec: MediaCodec? = null
    private var currentFile: File? = null
    private var outputStream: BufferedOutputStream? = null

    private var totalSamplesSubmitted: Long = 0L
    private var segmentStartSampleOffset: Long = 0L
    private var segmentStartTimeMs: Long = 0L
    private var framesSinceFlush: Int = 0

    private val pcmByteScratch = ByteArray(PCM_SCRATCH_BYTES)
    private val adtsPacketBuffer = ByteArray(AdtsHeaderCodec.MAX_ADTS_FRAME_LENGTH)
    private val bufferInfo = MediaCodec.BufferInfo()

    override fun beginSegment(startTimeMs: Long) {
        abortSegment()

        val targetFile = segmentFileProvider(startTimeMs)
        targetFile.parentFile?.mkdirs()

        val stream = BufferedOutputStream(FileOutputStream(targetFile), STREAM_BUFFER_BYTES)
        val startedCodec = createAndStartAacCodec(profile)

        currentFile = targetFile
        onActiveFileChanged(targetFile.absolutePath)
        outputStream = stream
        codec = startedCodec
        totalSamplesSubmitted = 0L
        segmentStartSampleOffset = 0L
        segmentStartTimeMs = startTimeMs
        framesSinceFlush = 0
    }

    override fun encodePcm(samples: ShortArray, offset: Int, length: Int) {
        val activeCodec = codec ?: return
        if (length <= 0) return
        require(offset >= 0 && offset + length <= samples.size) {
            "Invalid slice: offset=$offset, length=$length, size=${samples.size}"
        }

        var samplesRemaining = length
        var sampleCursor = offset

        while (samplesRemaining > 0) {
            val chunkSamples = min(samplesRemaining, pcmByteScratch.size / 2)
            shortsToLittleEndianBytes(samples, sampleCursor, chunkSamples, pcmByteScratch)
            feedBytesChunked(activeCodec, pcmByteScratch, chunkSamples * 2)
            sampleCursor += chunkSamples
            samplesRemaining -= chunkSamples
        }
    }

    override fun rotateSegment(splitTimeMs: Long, peakAmplitude: Int): EncodedSegmentSummary {
        val activeCodec = codec
        if (activeCodec != null) {
            drainOutput(activeCodec, waitForEos = false)
        }

        val oldFile = currentFile
        runCatching {
            outputStream?.flush()
            outputStream?.close()
        }

        val segmentSamples = (totalSamplesSubmitted - segmentStartSampleOffset).coerceAtLeast(0L)
        val durationMs = segmentSamples * 1_000L / profile.sampleRateHz
        val closedSummary = EncodedSegmentSummary(
            file = oldFile,
            startTimeMs = segmentStartTimeMs,
            endTimeMs = segmentStartTimeMs + durationMs,
            durationMs = durationMs,
            fileSizeBytes = oldFile?.length() ?: 0L,
            peakAmplitude = peakAmplitude,
            sampleRateHz = profile.sampleRateHz
        )

        val nextFile = segmentFileProvider(splitTimeMs)
        nextFile.parentFile?.mkdirs()
        currentFile = nextFile
        onActiveFileChanged(nextFile.absolutePath)
        outputStream = BufferedOutputStream(FileOutputStream(nextFile), STREAM_BUFFER_BYTES)
        segmentStartSampleOffset = totalSamplesSubmitted
        segmentStartTimeMs = splitTimeMs
        framesSinceFlush = 0

        return closedSummary
    }

    override fun finishSegment(endTimeMs: Long, peakAmplitude: Int): EncodedSegmentSummary {
        val activeCodec = codec
        val targetFile = currentFile

        try {
            if (activeCodec != null) {
                signalEndOfStream(activeCodec)
                drainOutput(activeCodec, waitForEos = true)
            }
            outputStream?.flush()
        } finally {
            releaseResources()
        }

        val segmentSamples = (totalSamplesSubmitted - segmentStartSampleOffset).coerceAtLeast(0L)
        val durationMs = segmentSamples * 1_000L / profile.sampleRateHz
        val fileSize = targetFile?.length() ?: 0L

        if (targetFile != null && fileSize == 0L) {
            runCatching { targetFile.delete() }
        }

        currentFile = null
        onActiveFileChanged(null)
        return EncodedSegmentSummary(
            file = if (fileSize > 0L) targetFile else null,
            startTimeMs = segmentStartTimeMs,
            endTimeMs = segmentStartTimeMs + durationMs,
            durationMs = durationMs,
            fileSizeBytes = fileSize,
            peakAmplitude = peakAmplitude,
            sampleRateHz = profile.sampleRateHz
        )
    }

    override fun abortSegment() {
        val staleFile = currentFile
        releaseResources()
        currentFile = null
        onActiveFileChanged(null)
        if (staleFile != null && staleFile.exists() && staleFile.length() == 0L) {
            runCatching { staleFile.delete() }
        }
    }

    private fun feedBytesChunked(activeCodec: MediaCodec, data: ByteArray, byteLength: Int) {
        var byteCursor = 0
        var spinAttempts = 0

        while (byteCursor < byteLength) {
            drainOutput(activeCodec, waitForEos = false)

            val inputIndex = activeCodec.dequeueInputBuffer(CODEC_TIMEOUT_US)
            if (inputIndex >= 0) {
                spinAttempts = 0
                val inputBuffer = activeCodec.getInputBuffer(inputIndex) ?: continue
                inputBuffer.clear()

                val remainingBytes = byteLength - byteCursor
                val rawChunk = min(remainingBytes, inputBuffer.remaining())
                val alignedChunk = (rawChunk / 2) * 2 // Keep 16-bit PCM sample alignment
                if (alignedChunk > 0) {
                    inputBuffer.put(data, byteCursor, alignedChunk)
                    val ptsUs = totalSamplesSubmitted * 1_000_000L / profile.sampleRateHz
                    activeCodec.queueInputBuffer(inputIndex, 0, alignedChunk, ptsUs, 0)
                    totalSamplesSubmitted += alignedChunk / 2
                    byteCursor += alignedChunk
                } else {
                    activeCodec.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
                }
            } else {
                spinAttempts++
                if (spinAttempts > MAX_INPUT_SPIN_ATTEMPTS) {
                    throw IllegalStateException("MediaCodec input queue stalled after $spinAttempts attempts")
                }
            }

            drainOutput(activeCodec, waitForEos = false)
        }
    }

    private fun signalEndOfStream(activeCodec: MediaCodec) {
        for (attempt in 0 until MAX_EOS_QUEUE_ATTEMPTS) {
            drainOutput(activeCodec, waitForEos = false)
            val inputIndex = activeCodec.dequeueInputBuffer(CODEC_TIMEOUT_US)
            if (inputIndex >= 0) {
                val ptsUs = totalSamplesSubmitted * 1_000_000L / profile.sampleRateHz
                activeCodec.queueInputBuffer(
                    inputIndex,
                    0,
                    0,
                    ptsUs,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
                return
            }
        }
    }

    private fun drainOutput(activeCodec: MediaCodec, waitForEos: Boolean) {
        val stream = outputStream ?: return
        var iterations = 0

        while (iterations < MAX_DRAIN_ITERATIONS) {
            iterations++
            val timeoutUs = if (waitForEos) CODEC_TIMEOUT_US else 0L
            val outputIndex = activeCodec.dequeueOutputBuffer(bufferInfo, timeoutUs)

            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!waitForEos) return
                    // Keep polling briefly while waiting for EOS output flush.
                }
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    // ADTS carries format parameters per frame; no container track header needed.
                }
                outputIndex >= 0 -> {
                    try {
                        val isCodecConfig =
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isEndOfStream =
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0

                        if (!isCodecConfig && bufferInfo.size > 0) {
                            val outBuf = activeCodec.getOutputBuffer(outputIndex)
                            if (outBuf != null) {
                                val payloadSize = bufferInfo.size
                                val totalPacketLen = payloadSize + AdtsHeaderCodec.ADTS_HEADER_SIZE
                                if (totalPacketLen <= adtsPacketBuffer.size) {
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + payloadSize)
                                    outBuf.get(
                                        adtsPacketBuffer,
                                        AdtsHeaderCodec.ADTS_HEADER_SIZE,
                                        payloadSize
                                    )
                                    AdtsHeaderCodec.writeAdtsHeaderMono(
                                        packet = adtsPacketBuffer,
                                        aacPayloadLen = payloadSize,
                                        sampleRate = profile.sampleRateHz
                                    )
                                    stream.write(adtsPacketBuffer, 0, totalPacketLen)
                                    framesSinceFlush++
                                    if (framesSinceFlush >= FLUSH_EVERY_FRAMES) {
                                        stream.flush()
                                        framesSinceFlush = 0
                                    }
                                }
                            }
                        }

                        if (isEndOfStream) {
                            return
                        }
                    } finally {
                        activeCodec.releaseOutputBuffer(outputIndex, false)
                    }
                }
            }
        }
    }

    private fun releaseResources() {
        runCatching { outputStream?.close() }
        outputStream = null

        val activeCodec = codec
        codec = null
        if (activeCodec != null) {
            runCatching { activeCodec.stop() }
            runCatching { activeCodec.release() }
        }
    }

    private fun createAndStartAacCodec(profile: SampleRateProfile): MediaCodec {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            profile.sampleRateHz,
            1
        ).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, profile.aacBitrateBps)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_CODEC_INPUT_BYTES)
        }

        return try {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
        } catch (primaryError: Throwable) {
            // Fallback to AOSP software AAC encoder if hardware DSP rejects e.g. 8kHz AAC-LC.
            MediaCodec.createByCodecName("c2.android.aac.encoder").apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
        }
    }

    private fun shortsToLittleEndianBytes(
        src: ShortArray,
        offset: Int,
        count: Int,
        dst: ByteArray
    ) {
        var dstIdx = 0
        val end = offset + count
        for (i in offset until end) {
            val sample = src[i].toInt()
            dst[dstIdx++] = (sample and 0xFF).toByte()
            dst[dstIdx++] = ((sample ushr 8) and 0xFF).toByte()
        }
    }

    companion object {
        private const val STREAM_BUFFER_BYTES = 8 * 1024
        private const val PCM_SCRATCH_BYTES = 4 * 1024
        private const val MAX_CODEC_INPUT_BYTES = 16 * 1024
        private const val CODEC_TIMEOUT_US = 10_000L
        private const val FLUSH_EVERY_FRAMES = 30 // ~1 second of AAC frames
        private const val MAX_INPUT_SPIN_ATTEMPTS = 100
        private const val MAX_EOS_QUEUE_ATTEMPTS = 40
        private const val MAX_DRAIN_ITERATIONS = 200
    }
}
