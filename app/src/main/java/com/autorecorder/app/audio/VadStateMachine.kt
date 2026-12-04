package com.autorecorder.app.audio

import kotlin.math.max
import kotlin.math.min

/**
 * Coordinates the three-level low-power pipeline:
 * `L0_SLEEP_GATE` (512ms batch RMS^2) -> `L1_VAD_VERIFY` (32ms Silero VAD) -> `L2_RECORDING` (ADTS AAC-LC).
 *
 * Guarantees the zero-duplication / anti-clipping ring-buffer invariant:
 * - During L0 & L1, every frame enters [PcmRingBuffer] before evaluation.
 * - On the critical confirmation frame F_k, [PcmRingBuffer.drainChronological] flushes all pre-roll
 *   plus F_k once into [PcmSegmentSink]; F_k is never fed a second time.
 * - Starting from F_{k+1} in L2, frames bypass [PcmRingBuffer] and stream straight to [PcmSegmentSink].
 */
class VadStateMachine(
    config: AudioPipelineConfig,
    private val vadDetector: VadDetector,
    private val segmentSink: PcmSegmentSink,
    private val onStateChanged: (PipelineState) -> Unit = {},
    private val onPeakAmplitude: (Int) -> Unit = {},
    private val onSegmentCompleted: (EncodedSegmentSummary) -> Unit = {}
) {

    var config: AudioPipelineConfig = config
        private set

    var state: PipelineState = PipelineState.L0_SLEEP_GATE
        private set

    private val frameSamples = config.profile.vadFrameSamples
    private val frameDurationMs = config.profile.frameDurationMs

    private val ringBuffer = PcmRingBuffer(config.profile.ringBufferCapacitySamples)
    private val energyGate = RmsEnergyGate(
        multiplier = config.sensitivity.l0Multiplier,
        lowBatteryMultiplier = config.lowBatteryMultiplier
    )

    private val drainScratch = ShortArray(config.profile.ringBufferCapacitySamples)
    private val warmupScratch = ShortArray(config.warmupFramesCount * frameSamples)

    private var l1FramesElapsed = 0
    private var l1ConsecutiveSpeechFrames = 0
    private var l1NoiseEnergyAccumulatorSq = 0L
    private var l1NoiseEnergyFrames = 0

    private var l2ConsecutiveSilenceFrames = 0
    private var l2SegmentSamplesEncoded = 0L
    private var l2SegmentPeakAmplitude = 0

    init {
        require(vadDetector.frameSizeSamples == frameSamples) {
            "VAD frame size (${vadDetector.frameSizeSamples}) != profile frame size ($frameSamples)"
        }
        vadDetector.setSensitivity(config.sensitivity.vadSensitivity)
    }

    /**
     * Dynamically updates runtime sensitivity / silence split / max duration without rebuilding pipeline.
     */
    fun updateConfig(newConfig: AudioPipelineConfig) {
        require(newConfig.profile == config.profile) {
            "SampleRateProfile change requires recreating VadStateMachine"
        }
        config = newConfig
        energyGate.multiplier = newConfig.sensitivity.l0Multiplier
        vadDetector.setSensitivity(newConfig.sensitivity.vadSensitivity)
    }

    /**
     * Processes one L0 batch read (typically 512ms = 16 sub-blocks of 32ms).
     *
     * @param batchEndTimeMs timestamp corresponding to the end of [batch].
     */
    fun processL0Batch(
        batch: ShortArray,
        length: Int = batch.size,
        batchEndTimeMs: Long,
        isLowBattery: Boolean = false
    ) {
        if (state != PipelineState.L0_SLEEP_GATE) {
            // Fallback if called right after an external state change.
            feedBatchAsRealtimeFrames(batch, length, batchEndTimeMs)
            return
        }

        val usableLen = (length / frameSamples) * frameSamples
        if (usableLen <= 0) return

        val decision = energyGate.evaluateBatch(
            batch = batch,
            batchLength = usableLen,
            subBlockSize = frameSamples,
            isLowBattery = isLowBattery
        )
        onPeakAmplitude(decision.peakAmplitude)

        if (!decision.triggered) {
            ringBuffer.write(batch, 0, usableLen)
            return
        }

        val triggerBlock = decision.firstTriggerSubBlockIndex
        val totalBlocks = usableLen / frameSamples

        // 1. Write pre-trigger sub-blocks (0 until triggerBlock) into the ring buffer.
        if (triggerBlock > 0) {
            ringBuffer.write(batch, 0, triggerBlock * frameSamples)
        }

        // 2. Transition to L1 and warm up Silero LSTM state using preceding audio without clearing buffer.
        transitionTo(PipelineState.L1_VAD_VERIFY)
        resetL1Counters()
        warmupVadFromRingBuffer()

        // 3. Evaluate sub-blocks from triggerBlock..totalBlocks-1 sequentially so short words inside
        //    this 512ms batch still count toward L1 confirmation and never get dropped.
        for (blockIdx in triggerBlock until totalBlocks) {
            val blockEndTimeMs = batchEndTimeMs - (totalBlocks - 1 - blockIdx).toLong() * frameDurationMs
            processRealtimeFrame(
                frame = batch,
                offset = blockIdx * frameSamples,
                length = frameSamples,
                frameEndTimeMs = blockEndTimeMs
            )
        }
    }

    /**
     * Processes a single 32ms real-time PCM frame in `L1_VAD_VERIFY` or `L2_RECORDING`.
     */
    fun processRealtimeFrame(
        frame: ShortArray,
        offset: Int = 0,
        length: Int = frameSamples,
        frameEndTimeMs: Long
    ) {
        require(length == frameSamples) { "Expected $frameSamples samples, got $length" }
        require(offset >= 0 && offset + length <= frame.size) {
            "Invalid slice: offset=$offset, length=$length, size=${frame.size}"
        }

        val peak = RmsEnergyGate.computePeakAmplitude(frame, offset, length)
        onPeakAmplitude(peak)

        when (state) {
            PipelineState.L0_SLEEP_GATE -> {
                // Single-frame call while in L0 (e.g., unit test or partial tail)
                ringBuffer.write(frame, offset, length)
            }
            PipelineState.L1_VAD_VERIFY -> handleL1Frame(frame, offset, length, peak, frameEndTimeMs)
            PipelineState.L2_RECORDING -> handleL2Frame(frame, offset, length, peak, frameEndTimeMs)
            PipelineState.WAITING_FOR_MIC,
            PipelineState.STOPPED -> Unit
        }
    }

    /**
     * Interrupts active L1/L2 capture (e.g. mic conflict, shutdown, or manual stop),
     * cleanly flushing any open recording segment before switching state.
     */
    fun interruptTo(targetState: PipelineState, nowMs: Long) {
        require(targetState == PipelineState.WAITING_FOR_MIC || targetState == PipelineState.STOPPED) {
            "interruptTo only accepts WAITING_FOR_MIC or STOPPED, got $targetState"
        }
        if (state == PipelineState.L2_RECORDING) {
            val summary = segmentSink.finishSegment(nowMs, l2SegmentPeakAmplitude)
            if (summary.file != null || summary.durationMs > 0L) {
                onSegmentCompleted(summary)
            }
        }
        ringBuffer.clear()
        resetL1Counters()
        resetL2Counters()
        transitionTo(targetState)
    }

    /**
     * Resumes monitoring from `WAITING_FOR_MIC` or `STOPPED` cleanly into `L0_SLEEP_GATE`.
     */
    fun resumeToSleepGate() {
        ringBuffer.clear()
        resetL1Counters()
        resetL2Counters()
        transitionTo(PipelineState.L0_SLEEP_GATE)
    }

    /**
     * Exposes current L0 noise floor RMS for diagnostics and tests.
     */
    fun currentNoiseFloorRms(): Int = energyGate.currentNoiseFloorRms()

    private fun handleL1Frame(
        frame: ShortArray,
        offset: Int,
        length: Int,
        peak: Int,
        frameEndTimeMs: Long
    ) {
        // Step 1: Write frame F_k to ring buffer BEFORE classification.
        ringBuffer.write(frame, offset, length)
        l1FramesElapsed++
        l1NoiseEnergyAccumulatorSq += RmsEnergyGate.computeMeanSquareDownsampled(frame, offset, length)
        l1NoiseEnergyFrames++

        val isSpeech = vadDetector.isSpeech(frame, offset, length)
        if (isSpeech) {
            l1ConsecutiveSpeechFrames++
        } else {
            l1ConsecutiveSpeechFrames = 0
        }

        if (l1ConsecutiveSpeechFrames >= config.l1ConfirmFrames) {
            // Confirm speech -> drain ring buffer ONCE (already includes pre-roll + F_k).
            val drainedCount = ringBuffer.drainChronological(drainScratch)
            val preRollDurationMs = drainedCount.toLong() * 1_000L / config.profile.sampleRateHz
            val segmentStartMs = (frameEndTimeMs - preRollDurationMs).coerceAtLeast(0L)

            l2SegmentPeakAmplitude = max(peak, RmsEnergyGate.computePeakAmplitude(drainScratch, 0, drainedCount))
            l2SegmentSamplesEncoded = drainedCount.toLong()
            l2ConsecutiveSilenceFrames = 0

            segmentSink.beginSegment(segmentStartMs)
            if (drainedCount > 0) {
                segmentSink.encodePcm(drainScratch, 0, drainedCount)
            }
            resetL1Counters()
            transitionTo(PipelineState.L2_RECORDING)
            return
        }

        if (l1FramesElapsed >= config.l1TimeoutFrames) {
            // False wake -> fold observed non-speech energy into noise floor so L0 cannot lock up.
            if (l1NoiseEnergyFrames > 0) {
                energyGate.absorbNoiseMeanSquare(l1NoiseEnergyAccumulatorSq / l1NoiseEnergyFrames)
            }
            resetL1Counters()
            transitionTo(PipelineState.L0_SLEEP_GATE)
        }
    }

    private fun handleL2Frame(
        frame: ShortArray,
        offset: Int,
        length: Int,
        peak: Int,
        frameEndTimeMs: Long
    ) {
        // Step 1: Bypass ring buffer completely in L2 and stream straight to encoder.
        if (peak > l2SegmentPeakAmplitude) {
            l2SegmentPeakAmplitude = peak
        }
        segmentSink.encodePcm(frame, offset, length)
        l2SegmentSamplesEncoded += length

        // Step 2: Roll over cleanly on ADTS boundary if max segment duration is reached.
        if (l2SegmentSamplesEncoded >= config.maxSegmentSamples) {
            val rotated = segmentSink.rotateSegment(frameEndTimeMs, l2SegmentPeakAmplitude)
            if (rotated.file != null || rotated.durationMs > 0L) {
                onSegmentCompleted(rotated)
            }
            l2SegmentSamplesEncoded = 0L
            l2SegmentPeakAmplitude = 0
        }

        // Step 3: Track trailing silence for segment split back to L0.
        val isSpeech = vadDetector.isSpeech(frame, offset, length)
        if (isSpeech) {
            l2ConsecutiveSilenceFrames = 0
        } else {
            l2ConsecutiveSilenceFrames++
        }

        if (l2ConsecutiveSilenceFrames >= config.silenceSplitFrames) {
            val finished = segmentSink.finishSegment(frameEndTimeMs, l2SegmentPeakAmplitude)
            if (finished.file != null || finished.durationMs > 0L) {
                onSegmentCompleted(finished)
            }
            ringBuffer.clear()
            resetL2Counters()
            transitionTo(PipelineState.L0_SLEEP_GATE)
        }
    }

    private fun warmupVadFromRingBuffer() {
        if (warmupScratch.isEmpty()) return
        val copied = ringBuffer.peekLatest(warmupScratch.size, warmupScratch)
        val fullFrames = copied / frameSamples
        for (i in 0 until fullFrames) {
            vadDetector.isSpeech(warmupScratch, i * frameSamples, frameSamples)
        }
    }

    private fun feedBatchAsRealtimeFrames(batch: ShortArray, length: Int, batchEndTimeMs: Long) {
        val totalBlocks = length / frameSamples
        for (blockIdx in 0 until totalBlocks) {
            val blockTimeMs = batchEndTimeMs - (totalBlocks - 1 - blockIdx).toLong() * frameDurationMs
            processRealtimeFrame(batch, blockIdx * frameSamples, frameSamples, blockTimeMs)
        }
    }

    private fun transitionTo(nextState: PipelineState) {
        if (state != nextState) {
            state = nextState
            onStateChanged(nextState)
        }
    }

    private fun resetL1Counters() {
        l1FramesElapsed = 0
        l1ConsecutiveSpeechFrames = 0
        l1NoiseEnergyAccumulatorSq = 0L
        l1NoiseEnergyFrames = 0
    }

    private fun resetL2Counters() {
        l2ConsecutiveSilenceFrames = 0
        l2SegmentSamplesEncoded = 0L
        l2SegmentPeakAmplitude = 0
    }
}
