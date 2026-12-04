package com.autorecorder.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class AdtsCodecAndScannerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `writeAdtsHeaderMono generates exact MPEG-4 ADTS bits for 16kHz and 8kHz`() {
        val payloadLen = 123
        val frameLen = payloadLen + 7 // 130 = 0b0_0000_1000_0010
        val packet16k = ByteArray(frameLen)

        AdtsHeaderCodec.writeAdtsHeaderMono(packet16k, aacPayloadLen = payloadLen, sampleRate = 16_000)

        assertEquals(0xFF.toByte(), packet16k[0])
        assertEquals(0xF1.toByte(), packet16k[1]) // MPEG-4, Layer=00, no CRC
        // profile=(2-1)=1 -> 01 << 6 = 0x40; freqIdx=8 -> 1000 << 2 = 0x20 => 0x60
        assertEquals(0x60.toByte(), packet16k[2])
        // chanCfg=1 -> 01 << 6 = 0x40; top 2 bits of 130 = 0 => 0x40
        assertEquals(0x40.toByte(), packet16k[3])
        // middle 8 bits of 130 (130 >> 3 = 16 = 0x10)
        assertEquals(0x10.toByte(), packet16k[4])
        // bottom 3 bits of 130 = 2 -> (2 << 5) | 0x1F = 0x5F
        assertEquals(0x5F.toByte(), packet16k[5])
        assertEquals(0xFC.toByte(), packet16k[6])

        // 8kHz -> freqIdx = 11 (0b1011 << 2 = 0x2C) -> 0x40 | 0x2C = 0x6C
        val packet8k = ByteArray(frameLen)
        AdtsHeaderCodec.writeAdtsHeaderMono(packet8k, aacPayloadLen = payloadLen, sampleRate = 8_000)
        assertEquals(0x6C.toByte(), packet8k[2])
    }

    @Test(expected = IllegalArgumentException::class)
    fun `writeAdtsHeaderMono rejects 13-bit overflow`() {
        val tooBigPayload = 8192 - 7
        val packet = ByteArray(8192)
        AdtsHeaderCodec.writeAdtsHeaderMono(packet, aacPayloadLen = tooBigPayload, sampleRate = 16_000)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `writeAdtsHeaderMono rejects undersized packet buffer`() {
        val packet = ByteArray(50)
        AdtsHeaderCodec.writeAdtsHeaderMono(packet, aacPayloadLen = 100, sampleRate = 16_000)
    }

    @Test
    fun `scanner computes exact duration across multi-frame stream and truncated tail`() {
        val stream = ByteArrayOutputStream()
        val framePayloads = listOf(80, 95, 110, 64, 120) // 5 frames * 64ms = 320ms at 16kHz

        for (payloadLen in framePayloads) {
            val packet = ByteArray(payloadLen + 7)
            for (i in 7 until packet.size) {
                packet[i] = (i and 0x7F).toByte() // avoid spurious 0xFF inside payload
            }
            AdtsHeaderCodec.writeAdtsHeaderMono(packet, payloadLen, sampleRate = 16_000)
            stream.write(packet)
        }

        val fullBytes = stream.toByteArray()
        val fullScan = AdtsFrameScanner.scanBytes(fullBytes)
        assertEquals(5, fullScan.validFrameCount)
        assertEquals(320L, fullScan.durationMs)
        assertEquals(16_000, fullScan.sampleRateHz)
        assertFalse(fullScan.hasTrailingPartialBytes)

        // Append an incomplete 6th frame (simulating 0% sudden power loss mid-write)
        val truncatedPacket = ByteArray(107)
        AdtsHeaderCodec.writeAdtsHeaderMono(truncatedPacket, aacPayloadLen = 100, sampleRate = 16_000)
        val corruptedBytes = fullBytes + truncatedPacket.copyOfRange(0, 40)

        val file = tempFolder.newFile("power_loss_orphan.aac").apply {
            writeBytes(corruptedBytes)
        }

        val fileScan = AdtsFrameScanner.scanFile(file)
        assertEquals(5, fileScan.validFrameCount)
        assertEquals(320L, fileScan.durationMs)
        assertEquals(fullBytes.size.toLong(), fileScan.validByteCount)
        assertTrue(fileScan.hasTrailingPartialBytes)
    }
}
