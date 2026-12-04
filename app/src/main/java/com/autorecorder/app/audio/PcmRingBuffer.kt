package com.autorecorder.app.audio

import kotlin.math.min

/**
 * Thread-safe fixed-capacity circular buffer holding 16-bit PCM mono samples.
 *
 * Pre-allocates storage once to avoid GC churn on the real-time audio capture thread.
 * Supports non-destructive [peekLatest] for Silero LSTM warmup and single-shot
 * [drainChronological] for L1 -> L2 pre-roll flushing without frame duplication.
 */
class PcmRingBuffer(val capacitySamples: Int) {

    init {
        require(capacitySamples > 0) { "capacitySamples must be positive: $capacitySamples" }
    }

    private val buffer = ShortArray(capacitySamples)
    private val lock = Any()
    private var writePos = 0
    private var count = 0

    /**
     * Appends [length] samples from [samples] starting at [offset].
     * Older samples are overwritten when total samples exceed [capacitySamples].
     */
    fun write(samples: ShortArray, offset: Int = 0, length: Int = samples.size) {
        require(offset >= 0 && length >= 0 && offset + length <= samples.size) {
            "Invalid slice: offset=$offset, length=$length, size=${samples.size}"
        }
        if (length == 0) return

        synchronized(lock) {
            if (length >= capacitySamples) {
                val tailStart = offset + (length - capacitySamples)
                System.arraycopy(samples, tailStart, buffer, 0, capacitySamples)
                writePos = 0
                count = capacitySamples
                return
            }

            val firstChunk = min(length, capacitySamples - writePos)
            System.arraycopy(samples, offset, buffer, writePos, firstChunk)

            val secondChunk = length - firstChunk
            if (secondChunk > 0) {
                System.arraycopy(samples, offset + firstChunk, buffer, 0, secondChunk)
            }

            writePos = (writePos + length) % capacitySamples
            count = min(capacitySamples, count + length)
        }
    }

    /**
     * Copies up to [maxSamples] most recent samples into [dest] in chronological order
     * without removing them from the buffer.
     *
     * @return actual number of samples copied.
     */
    fun peekLatest(maxSamples: Int, dest: ShortArray, destOffset: Int = 0): Int {
        require(maxSamples >= 0) { "maxSamples must be non-negative: $maxSamples" }
        require(destOffset >= 0 && destOffset <= dest.size) { "Invalid destOffset: $destOffset" }
        if (maxSamples == 0) return 0

        synchronized(lock) {
            return copyTailLocked(min(maxSamples, count), dest, destOffset)
        }
    }

    /**
     * Atomically copies all stored samples into [dest] in chronological order and resets the buffer.
     *
     * @return actual number of samples drained.
     */
    fun drainChronological(dest: ShortArray, destOffset: Int = 0): Int {
        require(destOffset >= 0 && destOffset <= dest.size) { "Invalid destOffset: $destOffset" }

        synchronized(lock) {
            val drained = copyTailLocked(count, dest, destOffset)
            writePos = 0
            count = 0
            return drained
        }
    }

    /**
     * Resets read/write pointers without reallocating backing memory.
     */
    fun clear() {
        synchronized(lock) {
            writePos = 0
            count = 0
        }
    }

    /**
     * Returns the current number of valid samples buffered.
     */
    fun size(): Int = synchronized(lock) { count }

    private fun copyTailLocked(requested: Int, dest: ShortArray, destOffset: Int): Int {
        if (requested == 0) return 0
        require(dest.size - destOffset >= requested) {
            "Destination too small: remaining=${dest.size - destOffset}, required=$requested"
        }

        val startPos = (writePos - requested + capacitySamples) % capacitySamples
        val firstChunk = min(requested, capacitySamples - startPos)
        System.arraycopy(buffer, startPos, dest, destOffset, firstChunk)

        val secondChunk = requested - firstChunk
        if (secondChunk > 0) {
            System.arraycopy(buffer, 0, dest, destOffset + firstChunk, secondChunk)
        }
        return requested
    }
}
