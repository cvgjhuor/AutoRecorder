package com.autorecorder.app.audio

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Result of scanning one L0 512ms batch buffer against the adaptive energy threshold.
 */
data class BatchEnergyDecision(
    val triggered: Boolean,
    val firstTriggerSubBlockIndex: Int,
    val batchMeanSquare: Long,
    val peakAmplitude: Int,
    val thresholdSquareUsed: Long
)

/**
 * Ultra-low-power L0 RMS^2 energy gate using 4x downsampled integer arithmetic (no sqrt in hot path)
 * and asymmetric exponential noise-floor tracking.
 */
class RmsEnergyGate(
    initialNoiseFloorRms: Double = DEFAULT_INITIAL_FLOOR_RMS,
    multiplier: Double = SensitivityPreset.MEDIUM.l0Multiplier,
    private val lowBatteryMultiplier: Double = 2.6
) {

    var multiplier: Double = multiplier
        set(value) {
            require(value >= 1.0) { "multiplier must be >= 1.0: $value" }
            field = value
        }

    var noiseFloorSquare: Double = (initialNoiseFloorRms * initialNoiseFloorRms)
        .coerceIn(MIN_FLOOR_SQUARE, MAX_FLOOR_SQUARE)
        private set

    /**
     * Evaluates all [subBlockSize]-sample sub-blocks inside [batch] (`0 until batchLength`).
     * If no sub-block exceeds the active threshold, updates the asymmetric noise floor.
     */
    fun evaluateBatch(
        batch: ShortArray,
        batchLength: Int = batch.size,
        subBlockSize: Int,
        isLowBattery: Boolean = false
    ): BatchEnergyDecision {
        require(batchLength >= 0 && batchLength <= batch.size) {
            "Invalid batchLength=$batchLength for size=${batch.size}"
        }
        require(subBlockSize > 0 && batchLength % subBlockSize == 0) {
            "batchLength ($batchLength) must be a multiple of subBlockSize ($subBlockSize)"
        }

        val thresholdSq = currentThresholdSquare(isLowBattery)
        val numBlocks = batchLength / subBlockSize
        if (numBlocks == 0) {
            return BatchEnergyDecision(
                triggered = false,
                firstTriggerSubBlockIndex = -1,
                batchMeanSquare = 0L,
                peakAmplitude = 0,
                thresholdSquareUsed = thresholdSq
            )
        }

        var firstTriggerIdx = -1
        var meanSqSum = 0L
        var peakAmp = 0

        for (blockIdx in 0 until numBlocks) {
            val start = blockIdx * subBlockSize
            val blockMeanSq = computeMeanSquareDownsampled(batch, start, subBlockSize)
            meanSqSum += blockMeanSq

            val blockPeak = computePeakAmplitude(batch, start, subBlockSize)
            if (blockPeak > peakAmp) peakAmp = blockPeak

            if (firstTriggerIdx == -1 && blockMeanSq > thresholdSq) {
                firstTriggerIdx = blockIdx
            }
        }

        val batchMeanSq = meanSqSum / numBlocks
        val triggered = firstTriggerIdx >= 0
        if (!triggered) {
            absorbNoiseMeanSquare(batchMeanSq)
        }

        return BatchEnergyDecision(
            triggered = triggered,
            firstTriggerSubBlockIndex = firstTriggerIdx,
            batchMeanSquare = batchMeanSq,
            peakAmplitude = peakAmp,
            thresholdSquareUsed = thresholdSq
        )
    }

    /**
     * Asymmetrically updates the background noise floor using [meanSquare]:
     * drops relatively quickly when surroundings quiet down ([ALPHA_DOWN]),
     * rises very slowly when surroundings get louder ([ALPHA_UP]).
     */
    fun absorbNoiseMeanSquare(meanSquare: Long) {
        val sampleSq = meanSquare.coerceAtLeast(0L).toDouble()
        val alpha = if (sampleSq < noiseFloorSquare) ALPHA_DOWN else ALPHA_UP
        noiseFloorSquare = ((1.0 - alpha) * noiseFloorSquare + alpha * sampleSq)
            .coerceIn(MIN_FLOOR_SQUARE, MAX_FLOOR_SQUARE)
    }

    fun currentThresholdSquare(isLowBattery: Boolean = false): Long {
        val activeMultiplier = if (isLowBattery) {
            max(multiplier, lowBatteryMultiplier)
        } else {
            multiplier
        }
        val dynamicThresholdSq = (noiseFloorSquare * activeMultiplier * activeMultiplier).toLong()
        return max(MIN_WAKE_THRESHOLD_SQUARE, dynamicThresholdSq)
    }

    fun currentNoiseFloorRms(): Int = sqrt(noiseFloorSquare).toInt()

    companion object {
        const val DEFAULT_INITIAL_FLOOR_RMS = 300.0
        const val MIN_FLOOR_SQUARE = 150.0 * 150.0
        const val MAX_FLOOR_SQUARE = 4000.0 * 4000.0
        const val MIN_WAKE_THRESHOLD_SQUARE = 450L * 450L

        const val ALPHA_DOWN = 0.20
        const val ALPHA_UP = 0.025
        const val DEFAULT_STRIDE = 4

        /**
         * Computes integer mean-square energy sampling every [stride]-th PCM sample.
         */
        fun computeMeanSquareDownsampled(
            samples: ShortArray,
            offset: Int = 0,
            length: Int = samples.size - offset,
            stride: Int = DEFAULT_STRIDE
        ): Long {
            require(offset >= 0 && length >= 0 && offset + length <= samples.size) {
                "Invalid range: offset=$offset, length=$length, size=${samples.size}"
            }
            require(stride > 0) { "stride must be > 0" }
            if (length == 0) return 0L

            var sum = 0L
            var count = 0
            var i = offset
            val end = offset + length
            while (i < end) {
                val sample = samples[i].toLong()
                sum += sample * sample
                count++
                i += stride
            }
            return if (count == 0) 0L else sum / count
        }

        /**
         * Returns the maximum absolute 16-bit PCM amplitude (0..32768) in the slice.
         */
        fun computePeakAmplitude(
            samples: ShortArray,
            offset: Int = 0,
            length: Int = samples.size - offset
        ): Int {
            require(offset >= 0 && length >= 0 && offset + length <= samples.size) {
                "Invalid range: offset=$offset, length=$length, size=${samples.size}"
            }
            var peak = 0
            val end = offset + length
            for (i in offset until end) {
                val amp = abs(samples[i].toInt())
                if (amp > peak) peak = amp
            }
            return peak
        }
    }
}
