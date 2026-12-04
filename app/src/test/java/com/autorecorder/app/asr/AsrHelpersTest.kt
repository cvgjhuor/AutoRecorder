package com.autorecorder.app.asr

import com.autorecorder.app.data.db.RecordingEntity
import com.autorecorder.app.ui.timeline.matchesRecordingSearch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class AsrHelpersTest {

    @Test
    fun `resampleLinearTo16k doubles sample count cleanly for 8kHz input`() {
        val input8k = FloatArray(100) { idx -> idx / 100f }
        val out16k = PcmDecoderChunker.resampleLinearTo16k(input8k, input8k.size, 8_000)
        assertEquals(200, out16k.size)
        assertTrue(abs(out16k[0] - 0f) < 1e-4f)
        assertTrue(abs(out16k[1] - 0.005f) < 1e-4f)
        assertTrue(abs(out16k[2] - 0.01f) < 1e-4f)
    }

    @Test
    fun `chunk accumulator prefers quiet gap inside soft to hard split window`() {
        val soft = 16_000 * 2
        val hard = 16_000 * 3
        val accumulator = PcmDecoderChunker.PcmChunkAccumulator(
            softSplitSamples = soft,
            hardMaxSamples = hard
        )

        val signal = FloatArray(16_000 * 4) { idx ->
            // Create a quiet pause band around sample index ~38,400 (2.4 s)
            if (idx in 38_000..40_000) 0.001f else 0.5f
        }
        val chunks = mutableListOf<FloatArray>()
        accumulator.append(signal) { chunks += it }
        accumulator.flush { chunks += it }

        assertEquals(2, chunks.size)
        assertTrue(
            "Expected split near pause (~38000..40000), got ${chunks[0].size}",
            chunks[0].size in 37_500..40_500
        )
        assertEquals(signal.size, chunks[0].size + chunks[1].size)
    }

    @Test
    fun `joinChunkTranscripts handles Chinese continuity and English word spacing`() {
        assertEquals(
            "今天讨论一下方案明天再确认",
            PcmDecoderChunker.joinChunkTranscripts(listOf("今天讨论一下方案", "  明天再确认  "))
        )
        assertEquals(
            "hello world",
            PcmDecoderChunker.joinChunkTranscripts(listOf("hello", "world"))
        )
    }

    @Test
    fun `inferModelTypeFromTokensSample distinguishes SenseVoice and Paraformer`() {
        assertEquals(
            "sensevoice",
            AsrModelManager.inferModelTypeFromTokensSample(listOf("<unk> 0", "<s> 1", "</s> 2", "▁hello 3"))
        )
        assertEquals(
            "paraformer",
            AsrModelManager.inferModelTypeFromTokensSample(listOf("<blank> 0", "你 10", "好 11", "at@@ 12"))
        )
    }

    @Test
    fun `matchesRecordingSearch checks transcript, note, dateKey, and fileName`() {
        val item = RecordingEntity(
            filePath = "/tmp/20261204_200000.aac",
            fileName = "20261204_200000.aac",
            dateKey = "2026-12-04",
            startTimeMs = 1000L,
            endTimeMs = 2000L,
            durationMs = 1000L,
            fileSizeBytes = 2048L,
            peakRms = 500,
            note = "项目预算对齐",
            transcript = "下周二先把 RK3588 部署跑通。"
        )
        assertTrue(matchesRecordingSearch(item, "rk3588"))
        assertTrue(matchesRecordingSearch(item, "预算"))
        assertTrue(matchesRecordingSearch(item, "2026-12-04"))
        assertFalse(matchesRecordingSearch(item, "不存在的关键词"))
    }
}
