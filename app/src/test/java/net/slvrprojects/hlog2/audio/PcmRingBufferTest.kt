package net.slvrprojects.hlog2.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PcmRingBufferTest {

    @Test
    fun returnsLastSamplesBeforeWrap() {
        val ring = PcmRingBuffer(capacity = 100, sampleRate = 1000)
        ring.write(ShortArray(50) { it.toShort() })
        val tail = ring.snapshotLastMillis(10)
        assertEquals(10, tail.size)
        assertArrayEquals(ShortArray(10) { (40 + it).toShort() }, tail)
    }

    @Test
    fun wrapsAroundAndKeepsChronologicalOrder() {
        val ring = PcmRingBuffer(capacity = 100, sampleRate = 1000)
        ring.write(ShortArray(250) { (it % 100).toShort() })
        val tail = ring.snapshotLastMillis(10)
        assertEquals(10, tail.size)
        assertArrayEquals(ShortArray(10) { (40 + it).toShort() }, tail)
    }

    @Test
    fun neverReturnsMoreThanBuffered() {
        val ring = PcmRingBuffer(capacity = 100, sampleRate = 1000)
        ring.write(ShortArray(20) { 7 })
        assertEquals(20, ring.snapshotLastMillis(1000).size)
    }

    @Test
    fun clampsToCapacity() {
        val ring = PcmRingBuffer(capacity = 100, sampleRate = 1000)
        ring.write(ShortArray(10_000) { 1 })
        assertEquals(100, ring.snapshotLastMillis(10_000).size)
        assertEquals(100L, ring.availableSamples())
    }

    @Test
    fun emptyBufferReturnsEmptyArray() {
        val ring = PcmRingBuffer(capacity = 100, sampleRate = 1000)
        assertEquals(0, ring.snapshotLastMillis(500).size)
    }

    @Test
    fun clearResetsData() {
        val ring = PcmRingBuffer(capacity = 100, sampleRate = 1000)
        ring.write(ShortArray(50) { 3 })
        ring.clear()
        assertEquals(0, ring.snapshotLastMillis(100).size)
    }
}
