package com.autorecorder.app.audio

/**
 * Low-level MPEG-4 ADTS (Audio Data Transport Stream) 7-byte header encoder.
 */
object AdtsHeaderCodec {

    const val ADTS_HEADER_SIZE = 7
    const val SAMPLES_PER_AAC_FRAME = 1024
    const val MAX_ADTS_FRAME_LENGTH = 8191 // 13-bit field maximum

    /**
     * Writes a 7-byte MPEG-4 ADTS header (no CRC, AAC-LC, Mono) into `packet[0..6]`.
     *
     * Caller contract:
     * - `packet[0..6]` is reserved for the header.
     * - Raw AAC elementary frame payload must already be copied at `packet[7 until 7 + aacPayloadLen]`.
     * - Supports `sampleRate` = `16000` (`freqIdx = 8`) or `8000` (`freqIdx = 11`).
     */
    fun writeAdtsHeaderMono(
        packet: ByteArray,
        aacPayloadLen: Int,
        sampleRate: Int = 16_000
    ) {
        require(aacPayloadLen >= 0) { "aacPayloadLen must be non-negative: $aacPayloadLen" }
        val frameLen = aacPayloadLen + ADTS_HEADER_SIZE
        require(frameLen in ADTS_HEADER_SIZE..MAX_ADTS_FRAME_LENGTH) {
            "ADTS frameLen out of 13-bit range: $frameLen"
        }
        require(packet.size >= frameLen) {
            "Buffer too small: ${packet.size} < $frameLen"
        }

        val audioObjectType = 2 // AAC-LC -> profile field = audioObjectType - 1 = 1
        val freqIdx = when (sampleRate) {
            16_000 -> 8
            8_000 -> 11
            else -> throw IllegalArgumentException("Unsupported sampleRate for ADTS: $sampleRate")
        }
        val chanCfg = 1 // Mono

        packet[0] = 0xFF.toByte()
        packet[1] = 0xF1.toByte() // MPEG-4 (ID=0), Layer=00, protection_absent=1 (no CRC)
        packet[2] = (((audioObjectType - 1) shl 6) + (freqIdx shl 2) + (chanCfg shr 2)).toByte()
        packet[3] = (((chanCfg and 3) shl 6) + (frameLen shr 11)).toByte()
        packet[4] = ((frameLen and 0x7FF) shr 3).toByte()
        packet[5] = (((frameLen and 7) shl 5) + 0x1F).toByte()
        packet[6] = 0xFC.toByte()
    }
}
