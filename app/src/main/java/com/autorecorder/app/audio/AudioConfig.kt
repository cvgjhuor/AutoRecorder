package com.autorecorder.app.audio

/**
 * Supported capture and encoding sample-rate profiles.
 */
enum class SampleRateProfile(
    val sampleRateHz: Int,
    val vadFrameSamples: Int,
    val aacBitrateBps: Int,
    val adtsFreqIdx: Int
) {
    STANDARD_16K(
        sampleRateHz = 16_000,
        vadFrameSamples = 512,
        aacBitrateBps = 32_000,
        adtsFreqIdx = 8
    ),
    LOW_POWER_8K(
        sampleRateHz = 8_000,
        vadFrameSamples = 256,
        aacBitrateBps = 16_000,
        adtsFreqIdx = 11
    );

    val frameDurationMs: Int
        get() = (vadFrameSamples * 1_000) / sampleRateHz

    val l0BatchSubBlocks: Int
        get() = 16 // 16 * 32 ms = 512 ms batch read in L0

    val l0BatchSamples: Int
        get() = vadFrameSamples * l0BatchSubBlocks

    val ringBufferCapacitySamples: Int
        get() = sampleRateHz * 2 // 2 seconds pre-roll
}

/**
 * Abstract VAD threshold levels decoupled from concrete third-party library enums.
 */
enum class VadSensitivity {
    NORMAL,
    AGGRESSIVE,
    VERY_AGGRESSIVE
}

/**
 * User-selectable sensitivity presets coupling L0 RMS multiplier and L1/L2 Silero mode.
 */
enum class SensitivityPreset(
    val l0Multiplier: Double,
    val vadSensitivity: VadSensitivity
) {
    HIGH(l0Multiplier = 1.8, vadSensitivity = VadSensitivity.NORMAL),
    MEDIUM(l0Multiplier = 2.2, vadSensitivity = VadSensitivity.AGGRESSIVE),
    LOW(l0Multiplier = 2.8, vadSensitivity = VadSensitivity.VERY_AGGRESSIVE)
}

/**
 * Core audio pipeline operational states.
 */
enum class PipelineState {
    STOPPED,
    WAITING_FOR_MIC,
    L0_SLEEP_GATE,
    L1_VAD_VERIFY,
    L2_RECORDING
}

/**
 * Immutable configuration for [VadStateMachine] and [AudioCapturePipeline].
 */
data class AudioPipelineConfig(
    val profile: SampleRateProfile = SampleRateProfile.STANDARD_16K,
    val sensitivity: SensitivityPreset = SensitivityPreset.MEDIUM,
    val l1ConfirmMs: Int = 300,
    val l1TimeoutMs: Int = 1_000,
    val silenceSplitMs: Int = 4_000,
    val maxSegmentMs: Long = 10 * 60 * 1_000L,
    val warmupFramesCount: Int = 6,
    val lowBatteryMultiplier: Double = 2.6
) {
    init {
        require(l1ConfirmMs in 32..l1TimeoutMs) {
            "l1ConfirmMs ($l1ConfirmMs) must be between 32 and l1TimeoutMs ($l1TimeoutMs)"
        }
        require(silenceSplitMs in 1_000..30_000) {
            "silenceSplitMs ($silenceSplitMs) out of range 1000..30000"
        }
        require(maxSegmentMs >= 1_000L) {
            "maxSegmentMs ($maxSegmentMs) must be >= 1000 ms"
        }
        require(warmupFramesCount >= 0) {
            "warmupFramesCount must be non-negative"
        }
    }

    val l1ConfirmFrames: Int
        get() = (l1ConfirmMs + profile.frameDurationMs - 1) / profile.frameDurationMs

    val l1TimeoutFrames: Int
        get() = (l1TimeoutMs + profile.frameDurationMs - 1) / profile.frameDurationMs

    val silenceSplitFrames: Int
        get() = (silenceSplitMs + profile.frameDurationMs - 1) / profile.frameDurationMs

    val maxSegmentSamples: Long
        get() = (maxSegmentMs * profile.sampleRateHz) / 1_000L
}
