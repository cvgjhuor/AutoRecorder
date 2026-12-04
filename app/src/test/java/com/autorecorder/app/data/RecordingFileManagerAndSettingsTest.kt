package com.autorecorder.app.data

import com.autorecorder.app.audio.SampleRateProfile
import com.autorecorder.app.audio.SensitivityPreset
import com.autorecorder.app.data.prefs.AppSettings
import com.autorecorder.app.data.storage.PublicExportManager
import com.autorecorder.app.data.storage.RecordingFileManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class RecordingFileManagerAndSettingsTest {

    @Test
    fun `default settings enforce Iron Rule 3 pauseOnSpeakerPlayback is false`() {
        val defaults = AppSettings()
        assertFalse(defaults.isRecordingEnabled)
        assertFalse(defaults.pauseOnSpeakerPlayback)
        assertEquals(SampleRateProfile.STANDARD_16K, defaults.sampleRateProfile)
        assertEquals(SensitivityPreset.MEDIUM, defaults.sensitivity)
        assertEquals(4_000, defaults.silenceSplitMs)
        assertEquals(10, defaults.maxSegmentMinutes)
        assertEquals(2048, defaults.maxStorageMb)
        assertEquals(30, defaults.maxRetentionDays)
    }

    @Test
    fun `parseStartTimeMsFromFileName parses standard and suffixed aac filenames`() {
        val standard = RecordingFileManager.parseStartTimeMsFromFileName("20261204_173015.aac")
        val suffixed = RecordingFileManager.parseStartTimeMsFromFileName("20261204_173015_2.aac")

        assertNotNull(standard)
        assertEquals(standard, suffixed)

        val ldt = Instant.ofEpochMilli(standard!!).atZone(ZoneId.systemDefault()).toLocalDateTime()
        assertEquals(2026, ldt.year)
        assertEquals(12, ldt.monthValue)
        assertEquals(4, ldt.dayOfMonth)
        assertEquals(17, ldt.hour)
        assertEquals(30, ldt.minute)
        assertEquals(15, ldt.second)

        assertNull(RecordingFileManager.parseStartTimeMsFromFileName("corrupt_name.aac"))
        assertNull(RecordingFileManager.parseStartTimeMsFromFileName("20261204_173015.m4a"))
    }

    @Test
    fun `toPipelineConfig clamps out of bounds slider values safely`() {
        val extreme = AppSettings(silenceSplitMs = 500, maxSegmentMinutes = 120)
        val cfg = extreme.toPipelineConfig()
        assertEquals(2_000, cfg.silenceSplitMs)
        assertEquals(30 * 60_000L, cfg.maxSegmentMs)
    }

    @Test
    fun `unlimited storage and retention zero values are preserved`() {
        val unlimited = AppSettings(maxStorageMb = 0, maxRetentionDays = 0)
        assertEquals(AppSettings.UNLIMITED, unlimited.maxStorageMb)
        assertEquals(AppSettings.UNLIMITED, unlimited.maxRetentionDays)
    }

    @Test
    fun `buildExportDisplayName sanitizes custom notes and preserves aac extension`() {
        assertEquals(
            "20261204_195800.aac",
            PublicExportManager.buildExportDisplayName("20261204_195800.aac", null)
        )
        assertEquals(
            "20261204_195800.aac",
            PublicExportManager.buildExportDisplayName("20261204_195800.aac", "   ")
        )
        assertEquals(
            "20261204_195800_客户_讨论_重点.aac",
            PublicExportManager.buildExportDisplayName("20261204_195800.aac", "  客户/讨论: 重点*? ")
        )
        val longName = PublicExportManager.buildExportDisplayName(
            "20261204_195800.aac",
            "a".repeat(60)
        )
        assertEquals("20261204_195800_${"a".repeat(32)}.aac", longName)
    }
}
