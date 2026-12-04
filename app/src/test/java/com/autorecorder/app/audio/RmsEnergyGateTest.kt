package com.autorecorder.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RmsEnergyGateTest {

    @Test
    fun `computeMeanSquareDownsampled uses stride 4 integer math`() {
        // Indices sampled at stride 4: 0 (100), 4 (200), 8 (300)
        val samples = shortArrayOf(100, 999, 999, 999, 200, 999, 999, 999, 300, 999, 999, 999)
        val expected = (100L * 100L + 200L * 200L + 300L * 300L) / 3L

        val actual = RmsEnergyGate.computeMeanSquareDownsampled(samples, offset = 0, length = samples.size)
        assertEquals(expected, actual)
    }

    @Test
    fun `computePeakAmplitude handles Short MIN_VALUE without overflow`() {
        val samples = shortArrayOf(0, -100, Short.MIN_VALUE, 1234)
        assertEquals(32768, RmsEnergyGate.computePeakAmplitude(samples))
    }

    @Test
    fun `evaluateBatch identifies first triggered sub-block index`() {
        val gate = RmsEnergyGate(initialNoiseFloorRms = 300.0, multiplier = 2.2)
        val subBlock = 512
        val batch = ShortArray(subBlock * 16) { 100 } // Quiet baseline (RMS=100 < 660)

        // Make sub-block #5 loud (amplitude 3000 >> threshold ~660)
        for (i in (5 * subBlock) until (6 * subBlock)) {
            batch[i] = 3000
        }

        val decision = gate.evaluateBatch(batch, subBlockSize = subBlock)
        assertTrue(decision.triggered)
        assertEquals(5, decision.firstTriggerSubBlockIndex)
        assertEquals(3000, decision.peakAmplitude)
    }

    @Test
    fun `asymmetric tracking drops faster than it rises`() {
        val gateDown = RmsEnergyGate(initialNoiseFloorRms = 1000.0)
        val beforeDown = gateDown.noiseFloorSquare
        gateDown.absorbNoiseMeanSquare(200L * 200L)
        val dropDelta = beforeDown - gateDown.noiseFloorSquare

        val gateUp = RmsEnergyGate(initialNoiseFloorRms = 1000.0)
        val beforeUp = gateUp.noiseFloorSquare
        gateUp.absorbNoiseMeanSquare(1800L * 1800L)
        val riseDelta = gateUp.noiseFloorSquare - beforeUp

        // alphaDown = 0.20, alphaUp = 0.025 -> dropping rate far exceeds rising rate
        assertTrue(dropDelta > riseDelta * 2.0)
    }

    @Test
    fun `low battery mode raises threshold above normal mode`() {
        val gate = RmsEnergyGate(
            initialNoiseFloorRms = 300.0,
            multiplier = 2.2,
            lowBatteryMultiplier = 2.6
        )
        // Signal RMS = 700 -> above normal threshold (300*2.2=660) but below low-battery (300*2.6=780)
        val batch = ShortArray(512 * 4) { 700 }

        val normalDecision = gate.evaluateBatch(batch, subBlockSize = 512, isLowBattery = false)
        assertTrue(normalDecision.triggered)

        val lowBatDecision = gate.evaluateBatch(batch, subBlockSize = 512, isLowBattery = true)
        assertFalse(lowBatDecision.triggered)
    }
}
