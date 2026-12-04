package com.autorecorder.app.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.concurrent.thread

class PcmRingBufferTest {

    @Test
    fun `write and drain preserves exact chronological order across wrap around`() {
        val ring = PcmRingBuffer(capacitySamples = 10)

        ring.write(shortArrayOf(1, 2, 3, 4, 5, 6))
        assertEquals(6, ring.size())

        // Write 7 more -> total 13, oldest 3 (1,2,3) overwritten, remaining 4..13
        ring.write(shortArrayOf(7, 8, 9, 10, 11, 12, 13))
        assertEquals(10, ring.size())

        val drained = ShortArray(10)
        val count = ring.drainChronological(drained)

        assertEquals(10, count)
        assertArrayEquals(shortArrayOf(4, 5, 6, 7, 8, 9, 10, 11, 12, 13), drained)
        assertEquals(0, ring.size())
    }

    @Test
    fun `single write larger than capacity retains only tail samples`() {
        val ring = PcmRingBuffer(capacitySamples = 5)
        ring.write(shortArrayOf(10, 20, 30, 40, 50, 60, 70, 80))

        assertEquals(5, ring.size())
        val out = ShortArray(5)
        val drained = ring.drainChronological(out)

        assertEquals(5, drained)
        assertArrayEquals(shortArrayOf(40, 50, 60, 70, 80), out)
    }

    @Test
    fun `peekLatest is non destructive and preserves chronological order`() {
        val ring = PcmRingBuffer(capacitySamples = 8)
        ring.write(shortArrayOf(1, 2, 3, 4, 5))
        ring.write(shortArrayOf(6, 7, 8, 9, 10)) // now holds 3..10

        val peekBuf = ShortArray(4)
        val peeked = ring.peekLatest(4, peekBuf)

        assertEquals(4, peeked)
        assertArrayEquals(shortArrayOf(7, 8, 9, 10), peekBuf)
        assertEquals(8, ring.size())

        val drainBuf = ShortArray(8)
        val drained = ring.drainChronological(drainBuf)
        assertEquals(8, drained)
        assertArrayEquals(shortArrayOf(3, 4, 5, 6, 7, 8, 9, 10), drainBuf)
    }

    @Test
    fun `clear empties buffer completely`() {
        val ring = PcmRingBuffer(capacitySamples = 16)
        ring.write(shortArrayOf(1, 2, 3, 4))
        ring.clear()

        assertEquals(0, ring.size())
        assertEquals(0, ring.peekLatest(4, ShortArray(4)))
        assertEquals(0, ring.drainChronological(ShortArray(16)))
    }

    @Test
    fun `concurrent writes and peeks do not corrupt bounds or throw`() {
        val ring = PcmRingBuffer(capacitySamples = 512)
        val writer = thread {
            val frame = ShortArray(64) { it.toShort() }
            repeat(500) {
                ring.write(frame)
            }
        }
        val peeker = thread {
            val buf = ShortArray(128)
            repeat(500) {
                ring.peekLatest(128, buf)
            }
        }
        writer.join()
        peeker.join()

        val finalDrain = ShortArray(512)
        val count = ring.drainChronological(finalDrain)
        assertEquals(512, count)
    }
}
