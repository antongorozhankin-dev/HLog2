package net.slvrprojects.hlog2.audio

/**
 * Fixed size PCM ring buffer used to keep the last N seconds of audio so that
 * a sample can be saved after the interesting event already happened.
 */
class PcmRingBuffer(val capacity: Int, val sampleRate: Int) {

    private val buffer = ShortArray(capacity)
    private var writePos = 0
    private var totalWritten = 0L

    @Synchronized
    fun write(data: ShortArray, length: Int = data.size) {
        val len = minOf(length, data.size)
        if (len <= 0) return
        var copied = 0
        while (copied < len) {
            val chunk = minOf(len - copied, capacity - writePos)
            System.arraycopy(data, copied, buffer, writePos, chunk)
            writePos = (writePos + chunk) % capacity
            copied += chunk
        }
        totalWritten += len
    }

    /** Returns the last [millis] of audio in chronological order (may be shorter). */
    @Synchronized
    fun snapshotLastMillis(millis: Int): ShortArray {
        if (millis <= 0) return ShortArray(0)
        val requested = (sampleRate.toLong() * millis / 1000L).toInt()
        val available = minOf(requested.toLong(), totalWritten, capacity.toLong()).toInt()
        if (available <= 0) return ShortArray(0)
        val out = ShortArray(available)
        val start = ((writePos - available) % capacity + capacity) % capacity
        val first = minOf(available, capacity - start)
        System.arraycopy(buffer, start, out, 0, first)
        if (first < available) {
            System.arraycopy(buffer, 0, out, first, available - first)
        }
        return out
    }

    @Synchronized
    fun clear() {
        writePos = 0
        totalWritten = 0L
    }

    @Synchronized
    fun availableSamples(): Long = minOf(totalWritten, capacity.toLong())
}
