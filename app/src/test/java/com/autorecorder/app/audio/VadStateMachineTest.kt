package com.autorecorder.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VadStateMachineTest {

    private class ScriptedVadDetector(
        override val frameSizeSamples: Int,
        private val speechPredicate: (ShortArray, Int) -> Boolean
    ) : VadDetector {
        var lastSensitivity: VadSensitivity? = null
        var callCount = 0

        override fun setSensitivity(sensitivity: VadSensitivity) {
            lastSensitivity = sensitivity
        }

        override fun isSpeech(frame: ShortArray, offset: Int, length: Int): Boolean {
            callCount++
            return speechPredicate(frame, offset)
        }

        override fun close() = Unit
    }

    private class RecordingSegmentSink(
        private val sampleRateHz: Int
    ) : PcmSegmentSink {
        val segments = mutableListOf<List<Short>>()
        val rotatedIndices = mutableListOf<Int>()
        private var currentSamples = mutableListOf<Short>()
        private var startMs = 0L

        override fun beginSegment(startTimeMs: Long) {
            currentSamples = mutableListOf()
            startMs = startTimeMs
        }

        override fun encodePcm(samples: ShortArray, offset: Int, length: Int) {
            for (i in offset until (offset + length)) {
                currentSamples.add(samples[i])
            }
        }

        override fun rotateSegment(splitTimeMs: Long, peakAmplitude: Int): EncodedSegmentSummary {
            val captured = currentSamples.toList()
            segments.add(captured)
            rotatedIndices.add(segments.size - 1)
            val durationMs = captured.size.toLong() * 1_000L / sampleRateHz
            currentSamples = mutableListOf()
            val summary = EncodedSegmentSummary(
                file = File("segment_${segments.size}.aac"),
                startTimeMs = startMs,
                endTimeMs = startMs + durationMs,
                durationMs = durationMs,
                fileSizeBytes = 1024L,
                peakAmplitude = peakAmplitude,
                sampleRateHz = sampleRateHz
            )
            startMs = splitTimeMs
            return summary
        }

        override fun finishSegment(endTimeMs: Long, peakAmplitude: Int): EncodedSegmentSummary {
            val captured = currentSamples.toList()
            segments.add(captured)
            currentSamples = mutableListOf()
            val durationMs = captured.size.toLong() * 1_000L / sampleRateHz
            return EncodedSegmentSummary(
                file = File("segment_${segments.size}.aac"),
                startTimeMs = startMs,
                endTimeMs = startMs + durationMs,
                durationMs = durationMs,
                fileSizeBytes = 2048L,
                peakAmplitude = peakAmplitude,
                sampleRateHz = sampleRateHz
            )
        }

        override fun abortSegment() {
            currentSamples.clear()
        }
    }

    @Test
    fun `ring buffer drain produces zero duplication and zero dropped samples at L1 to L2 boundary`() {
        val config = AudioPipelineConfig(
            profile = SampleRateProfile.STANDARD_16K,
            l1ConfirmMs = 300, // 10 frames = 320 ms
            l1TimeoutMs = 1_000,
            silenceSplitMs = 1_280, // 40 frames (keep test fast & explicit)
            warmupFramesCount = 4
        )
        val frameSize = config.profile.vadFrameSamples // 512

        // Tag every frame with an explicit monotonic frame marker in sample[0]..sample[511]
        //Quiet frames: value = frameId (small positive <= 150)
        //Speech frames: value = 5000 + frameId (loud > threshold AND unique per sample!)
        //Wait: to distinguish EVERY sample uniquely without exceeding Short.MAX_VALUE:
        //Encode frameIndex in sample[0] and sampleOffset in sample[1] and loudness in sample[2..511]!
        //Even simpler: test with consecutive frameId stored in sample[0] and sampleIndex in sample[1]
        fun makeFrame(frameId: Int, isSpeech: Boolean): ShortArray {
            val amp: Short = if (isSpeech) 3000 else 100
            return ShortArray(frameSize) { i ->
                when (i) {
                    0 -> frameId.toShort()
                    1 -> (if (isSpeech) 1 else 0).toShort()
                    else -> amp
                }
            }
        }

        // Warmup peek calls VAD on historical frames with sample[1] == 0 (non-speech),
        // speech frames have sample[1] == 1.
        val vad = ScriptedVadDetector(frameSize) { frame, offset ->
            frame[offset + 1].toInt() == 1
        }
        val sink = RecordingSegmentSink(config.profile.sampleRateHz)
        val completed = mutableListOf<EncodedSegmentSummary>()
        val machine = VadStateMachine(
            config = config,
            vadDetector = vad,
            segmentSink = sink,
            onSegmentCompleted = { completed.add(it) }
        )

        var nowMs = 10_000L

        // 1. Feed 1 L0 quiet batch (16 frames, frameIds 0..15)
        val l0QuietBatch = ShortArray(frameSize * 16)
        for (b in 0 until 16) {
            System.arraycopy(makeFrame(b, isSpeech = false), 0, l0QuietBatch, b * frameSize, frameSize)
        }
        nowMs += 512
        machine.processL0Batch(l0QuietBatch, batchEndTimeMs = nowMs)
        assertEquals(PipelineState.L0_SLEEP_GATE, machine.state)

        // 2. Feed L0 batch containing speech onset at sub-block 4 (frameIds 16..31: 16..19 quiet, 20..31 speech = 12 frames >= 10)
        val l0TriggerBatch = ShortArray(frameSize * 16)
        for (b in 0 until 16) {
            val frameId = 16 + b
            val speech = b >= 4
            System.arraycopy(makeFrame(frameId, isSpeech = speech), 0, l0TriggerBatch, b * frameSize, frameSize)
        }
        nowMs += 512
        machine.processL0Batch(l0TriggerBatch, batchEndTimeMs = nowMs)

        // 12 speech frames (20..31) inside the batch already crossed 10 frames (confirm at frameId 29),
        // and frames 30..31 streamed directly into L2!
        assertEquals(PipelineState.L2_RECORDING, machine.state)

        // 3. Stream 5 more speech frames in L2 (frameIds 32..36)
        for (frameId in 32..36) {
            nowMs += 32
            machine.processRealtimeFrame(makeFrame(frameId, isSpeech = true), frameEndTimeMs = nowMs)
        }
        assertEquals(PipelineState.L2_RECORDING, machine.state)

        // 4. Stream 40 trailing silence frames (frameIds 37..76) -> triggers split back to L0
        for (frameId in 37..76) {
            nowMs += 32
            machine.processRealtimeFrame(makeFrame(frameId, isSpeech = false), frameEndTimeMs = nowMs)
        }

        assertEquals(PipelineState.L0_SLEEP_GATE, machine.state)
        assertEquals(1, sink.segments.size)
        assertEquals(1, completed.size)

        // Verify exact contiguous frameIds 0..76 with zero gaps and zero duplicates!
        val encoded = sink.segments.first()
        assertEquals(77 * frameSize, encoded.size)
        for (expectedId in 0..76) {
            val actualId = encoded[expectedId * frameSize].toInt()
            assertEquals("Frame mismatch at index $expectedId", expectedId, actualId)
        }
    }

    @Test
    fun `short utterance contained inside single 512ms L0 batch still triggers L2`() {
        val config = AudioPipelineConfig(
            profile = SampleRateProfile.STANDARD_16K,
            l1ConfirmMs = 300, // 10 frames
            silenceSplitMs = 1_000
        )
        val frameSize = config.profile.vadFrameSamples
        val vad = ScriptedVadDetector(frameSize) { frame, offset ->
            frame[offset + 1].toInt() == 1
        }
        val sink = RecordingSegmentSink(config.profile.sampleRateHz)
        val machine = VadStateMachine(config, vad, sink)

        // Batch has 3 quiet frames then 11 speech frames then 2 quiet frames = 16 frames total
        val batch = ShortArray(frameSize * 16)
        for (b in 0 until 16) {
            val isSpeech = b in 3..13
            val amp: Short = if (isSpeech) 3500 else 100
            for (i in 0 until frameSize) {
                batch[b * frameSize + i] = when (i) {
                    0 -> b.toShort()
                    1 -> (if (isSpeech) 1 else 0).toShort()
                    else -> amp
                }
            }
        }

        machine.processL0Batch(batch, batchEndTimeMs = 5_000L)
        assertEquals(PipelineState.L2_RECORDING, machine.state)
    }

    @Test
    fun `L1 timeout returns to L0 without writing file and updates noise floor`() {
        val config = AudioPipelineConfig(
            profile = SampleRateProfile.STANDARD_16K,
            l1ConfirmMs = 300,
            l1TimeoutMs = 1_000 // 32 frames
        )
        val frameSize = config.profile.vadFrameSamples

        // Always returns false (e.g., loud keyboard clack / fan noise, not human speech)
        val vad = ScriptedVadDetector(frameSize) { _, _ -> false }
        val sink = RecordingSegmentSink(config.profile.sampleRateHz)
        val machine = VadStateMachine(config, vad, sink)

        val initialFloor = machine.currentNoiseFloorRms()

        // L0 batch with loud non-speech signal (amp 1200) triggers L0 -> L1
        val loudNonSpeechBatch = ShortArray(frameSize * 16) { 1200 }
        machine.processL0Batch(loudNonSpeechBatch, batchEndTimeMs = 1_000L)
        assertEquals(PipelineState.L1_VAD_VERIFY, machine.state)

        // Feed remaining 16 frames to cross 32 frames L1 timeout
        val singleFrame = ShortArray(frameSize) { 1200 }
        var nowMs = 1_000L
        repeat(16) {
            nowMs += 32
            machine.processRealtimeFrame(singleFrame, frameEndTimeMs = nowMs)
        }

        assertEquals(PipelineState.L0_SLEEP_GATE, machine.state)
        assertEquals(0, sink.segments.size)
        assertTrue(machine.currentNoiseFloorRms() > initialFloor)
    }

    @Test
    fun `max segment duration rolls over seamlessly while remaining in L2`() {
        val config = AudioPipelineConfig(
            profile = SampleRateProfile.STANDARD_16K,
            l1ConfirmMs = 160, // 5 frames
            l1TimeoutMs = 1_000,
            silenceSplitMs = 1_000, // ~32 frames
            maxSegmentMs = 1_000L // 1 second (16,000 samples) for fast roll-over test
        )
        val frameSize = config.profile.vadFrameSamples
        val vad = ScriptedVadDetector(frameSize) { frame, offset ->
            frame[offset + 1].toInt() == 1
        }
        val sink = RecordingSegmentSink(config.profile.sampleRateHz)
        val completed = mutableListOf<EncodedSegmentSummary>()
        val machine = VadStateMachine(
            config = config,
            vadDetector = vad,
            segmentSink = sink,
            onSegmentCompleted = { completed.add(it) }
        )

        fun speechFrame(id: Int) = ShortArray(frameSize) { i ->
            when (i) {
                0 -> id.toShort()
                1 -> 1.toShort()
                else -> 3200
            }
        }

        // Batch with 16 speech frames -> confirms at frame 4 (5*512=2560 samples) + streams 5..15 -> 8192 samples total
        val batch = ShortArray(frameSize * 16)
        for (b in 0 until 16) {
            System.arraycopy(speechFrame(b), 0, batch, b * frameSize, frameSize)
        }
        var nowMs = 2_000L
        machine.processL0Batch(batch, batchEndTimeMs = nowMs)
        assertEquals(PipelineState.L2_RECORDING, machine.state)

        // Stream another 25 speech frames -> crosses 16,000 samples (~31.25 frames) -> rotates once!
        for (id in 16..40) {
            nowMs += 32
            machine.processRealtimeFrame(speechFrame(id), frameEndTimeMs = nowMs)
        }
        assertEquals(PipelineState.L2_RECORDING, machine.state)
        assertEquals(1, completed.size)
        assertEquals(1, sink.rotatedIndices.size)

        // End recording cleanly via interruptTo(STOPPED)
        machine.interruptTo(PipelineState.STOPPED, nowMs + 32)
        assertEquals(PipelineState.STOPPED, machine.state)
        assertEquals(2, completed.size)

        // Combined segments must preserve contiguous sample stream 0..40 without missing/duplicate frames
        val allFrames = sink.segments.flatten()
        assertEquals(41 * frameSize, allFrames.size)
        for (id in 0..40) {
            assertEquals(id, allFrames[id * frameSize].toInt())
        }
    }
}
