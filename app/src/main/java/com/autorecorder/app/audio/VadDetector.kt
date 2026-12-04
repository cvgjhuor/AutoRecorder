package com.autorecorder.app.audio

import java.io.Closeable

/**
 * Frame-level voice activity detector abstraction enabling deterministic JVM unit testing.
 */
interface VadDetector : Closeable {
    val frameSizeSamples: Int

    fun setSensitivity(sensitivity: VadSensitivity)

    /**
     * Evaluates a single PCM frame starting at [offset] with length [length] == [frameSizeSamples].
     */
    fun isSpeech(
        frame: ShortArray,
        offset: Int = 0,
        length: Int = frameSizeSamples
    ): Boolean
}
