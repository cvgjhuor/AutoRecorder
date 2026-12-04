package com.autorecorder.app.audio

import android.content.Context
import com.konovalov.vad.silero.VadSilero
import com.konovalov.vad.silero.config.FrameSize
import com.konovalov.vad.silero.config.Mode
import com.konovalov.vad.silero.config.SampleRate

/**
 * Silero ONNX VAD wrapper backed by `com.konovalov.vad.silero.VadSilero` (v2.0.9).
 *
 * Internal hysteresis timers (`speechDurationMs`, `silenceDurationMs`) are forced to `0` so
 * frame-confirmation and silence-split timing remain exclusively controlled by [VadStateMachine].
 */
class SileroVadDetector(
    context: Context,
    profile: SampleRateProfile,
    initialSensitivity: VadSensitivity = VadSensitivity.AGGRESSIVE
) : VadDetector {

    override val frameSizeSamples: Int = profile.vadFrameSamples

    private val scratchFrame = ShortArray(frameSizeSamples)

    @Volatile
    private var closed = false

    private val vadSilero: VadSilero = VadSilero(
        context = context.applicationContext,
        sampleRate = when (profile) {
            SampleRateProfile.STANDARD_16K -> SampleRate.SAMPLE_RATE_16K
            SampleRateProfile.LOW_POWER_8K -> SampleRate.SAMPLE_RATE_8K
        },
        frameSize = when (profile) {
            SampleRateProfile.STANDARD_16K -> FrameSize.FRAME_SIZE_512
            SampleRateProfile.LOW_POWER_8K -> FrameSize.FRAME_SIZE_256
        },
        mode = mapMode(initialSensitivity),
        speechDurationMs = 0,
        silenceDurationMs = 0
    )

    override fun setSensitivity(sensitivity: VadSensitivity) {
        if (!closed) {
            vadSilero.mode = mapMode(sensitivity)
        }
    }

    override fun isSpeech(frame: ShortArray, offset: Int, length: Int): Boolean {
        if (closed) return false
        require(length == frameSizeSamples) {
            "Expected $frameSizeSamples samples, got $length"
        }
        require(offset >= 0 && offset + length <= frame.size) {
            "Invalid slice: offset=$offset, length=$length, size=${frame.size}"
        }

        return if (offset == 0 && frame.size == frameSizeSamples) {
            vadSilero.isSpeech(frame)
        } else {
            System.arraycopy(frame, offset, scratchFrame, 0, frameSizeSamples)
            vadSilero.isSpeech(scratchFrame)
        }
    }

    override fun close() {
        if (!closed) {
            closed = true
            runCatching { vadSilero.close() }
        }
    }

    private fun mapMode(sensitivity: VadSensitivity): Mode = when (sensitivity) {
        VadSensitivity.NORMAL -> Mode.NORMAL
        VadSensitivity.AGGRESSIVE -> Mode.AGGRESSIVE
        VadSensitivity.VERY_AGGRESSIVE -> Mode.VERY_AGGRESSIVE
    }
}
