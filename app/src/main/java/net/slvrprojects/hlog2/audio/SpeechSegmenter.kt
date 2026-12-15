package net.slvrprojects.hlog2.audio

/**
 * Energy VAD that cuts a continuous microphone stream into speech segments for
 * the callsign model.
 *
 * Mirrors the dataset segmenter: speech is detected relative to an adaptive
 * noise floor, up to [preRollMs] of audio before speech is kept, a pause of
 * [hangoverMs] closes the segment, trailing silence is trimmed and very long
 * transmissions are cut at [maxDurationMs].  No samples are dropped between
 * segments: after the hangover the pre-roll still overlaps the tail.
 */
class SpeechSegmenter(
    sampleRate: Int = 16000,
    private val frameMs: Int = 20,
    private val thresholdDb: Float = 8f,
    private val warmupFrames: Int = 3,
    private val hangoverMs: Int = 1200,
    preRollMs: Int = 600,
    tailMs: Int = 600,
    private val minVoicedMs: Int = 200,
    private val maxDurationMs: Int = 20_000,
) {

    data class Segment(
        val samples: ShortArray,
        val startUtcMs: Long,
        val durationMs: Long,
    )

    private val frameSize = sampleRate * frameMs / 1000
    private val preRollFrames = maxOf(1, preRollMs / frameMs)
    private val tailFrames = maxOf(1, tailMs / frameMs)

    private val ring = Array(preRollFrames) { ShortArray(frameSize) }
    private var ringPos = 0
    private var ringFilled = 0

    // Estimate the ambient floor from ~500 ms of audio before detecting speech.
    // Starting from the very first frame is unreliable: AudioRecord often
    // delivers digital silence (-120 dB) first, leaving the floor far below the
    // real noise and turning all ambient sound into one endless "voiced" segment.
    private val calibrationFrames = maxOf(1, 500 / frameMs)
    private val calibrationLevels = FloatArray(calibrationFrames)
    private var calibrationCount = 0

    private var noiseFloorDb = -95f
    private var floorInitialised = false
    private var voicedRun = 0

    private var inSegment = false
    private var segmentStartUtcMs = 0L
    private var lastVoicedMs = 0L
    private var lastVoicedFrameIndex = -1
    private var voicedFramesInSegment = 0
    private var framesInSegment = 0
    private val buffer = ShortBuilder(maxOf(frameSize * 16, sampleRate * 4))

    var noiseFloor: Float
        get() = noiseFloorDb
        private set(value) {
            noiseFloorDb = value
        }

    /** Optional diagnostics hook for the Android log; unused in unit tests. */
    var onDebug: ((String) -> Unit)? = null

    fun onFrame(
        frame: ShortArray,
        length: Int,
        levelDb: Float,
        timestampMs: Long,
    ): Segment? {
        val copyLength = minOf(length, frameSize, frame.size)
        val slot = ring[ringPos]
        java.util.Arrays.fill(slot, 0)
        System.arraycopy(frame, 0, slot, 0, copyLength)
        ringPos = (ringPos + 1) % preRollFrames
        if (ringFilled < preRollFrames) ringFilled++

        if (!floorInitialised) {
            calibrationLevels[calibrationCount++] = levelDb
            if (calibrationCount < calibrationFrames) return null
            noiseFloorDb = estimateInitialFloor()
            floorInitialised = true
            onDebug?.invoke("калибровка завершена: noiseFloor=${"%.1f".format(noiseFloorDb)}дБ")
            return null
        }

        val voiced = updateNoiseFloor(levelDb)

        if (!inSegment) {
            if (voiced) voicedRun++ else voicedRun = 0
            if (voicedRun < warmupFrames) return null
            startSegment(timestampMs)
            return null
        }

        appendFrame(slot)
        if (voiced) {
            lastVoicedMs = timestampMs
            lastVoicedFrameIndex = framesInSegment - 1
            voicedFramesInSegment++
        }

        val durationMs = framesInSegment.toLong() * frameMs
        val silenceMs = timestampMs - lastVoicedMs
        if (silenceMs < hangoverMs && durationMs < maxDurationMs) return null
        return finishSegment()
    }

    /** Emits the current segment when capture stops before the hangover ends. */
    fun flush(): Segment? = if (inSegment) finishSegment() else null

    fun reset() {
        floorInitialised = false
        noiseFloorDb = -95f
        calibrationCount = 0
        voicedRun = 0
        resetSegment()
        ringPos = 0
        ringFilled = 0
    }

    private fun startSegment(timestampMs: Long) {
        val startIndex = (ringPos - ringFilled + preRollFrames) % preRollFrames
        buffer.clear()
        for (i in 0 until ringFilled) {
            val slot = ring[(startIndex + i) % preRollFrames]
            buffer.append(slot, frameSize)
        }
        framesInSegment = ringFilled
        segmentStartUtcMs = timestampMs - (ringFilled - 1).toLong() * frameMs
        lastVoicedMs = timestampMs
        lastVoicedFrameIndex = framesInSegment - 1
        voicedFramesInSegment = warmupFrames
        inSegment = true
        onDebug?.invoke(
            "сегмент начат: preRoll=$ringFilled кадров, noiseFloor=${"%.1f".format(noiseFloorDb)}дБ",
        )
    }

    private fun appendFrame(frame: ShortArray) {
        buffer.append(frame, frameSize)
        framesInSegment++
    }

    private fun finishSegment(): Segment? {
        val voicedMs = voicedFramesInSegment.toLong() * frameMs
        val keepFrames = minOf(framesInSegment, lastVoicedFrameIndex + 1 + tailFrames)
        onDebug?.invoke(
            "сегмент завершён: voiced=${voicedFramesInSegment} кадров (${voicedMs}мс), " +
                "frames=${framesInSegment}, keep=$keepFrames",
        )
        val result = if (lastVoicedFrameIndex >= 0 && voicedMs >= minVoicedMs && keepFrames > 0) {
            val sampleCount = keepFrames * frameSize
            Segment(
                samples = buffer.copyPrefix(sampleCount),
                startUtcMs = segmentStartUtcMs,
                durationMs = keepFrames.toLong() * frameMs,
            )
        } else {
            null
        }
        resetSegment()
        return result
    }

    private fun resetSegment() {
        inSegment = false
        voicedRun = 0
        lastVoicedFrameIndex = -1
        voicedFramesInSegment = 0
        framesInSegment = 0
        buffer.clear()
    }

    private fun estimateInitialFloor(): Float {
        val nonSilent = calibrationLevels.filter { it > -90f }.sorted()
        if (nonSilent.isEmpty()) return -90f
        // 20th percentile ignores short speech onsets while rejecting isolated
        // digital-silence frames.
        val index = ((nonSilent.size - 1) * 0.2f).toInt().coerceIn(0, nonSilent.size - 1)
        return nonSilent[index].coerceIn(-95f, -30f)
    }

    /** Adapts the floor and returns whether the current frame is voiced. */
    private fun updateNoiseFloor(levelDb: Float): Boolean {
        val threshold = noiseFloorDb + thresholdDb
        if (levelDb < noiseFloorDb) {
            noiseFloorDb += (levelDb - noiseFloorDb) * 0.05f
        } else if (levelDb <= threshold) {
            noiseFloorDb += (levelDb - noiseFloorDb) * 0.01f
        }
        noiseFloorDb = noiseFloorDb.coerceIn(-95f, -20f)
        return levelDb > noiseFloorDb + thresholdDb
    }

    private class ShortBuilder(initialCapacity: Int) {
        private var data = ShortArray(maxOf(initialCapacity, 1024))
        private var size = 0

        fun clear() {
            size = 0
        }

        fun append(values: ShortArray, count: Int) {
            ensureCapacity(size + count)
            System.arraycopy(values, 0, data, size, count)
            size += count
        }

        fun copyPrefix(count: Int): ShortArray = data.copyOfRange(0, size.coerceAtMost(count))

        private fun ensureCapacity(required: Int) {
            if (required <= data.size) return
            var capacity = data.size
            while (capacity < required) capacity *= 2
            data = data.copyOf(capacity)
        }
    }
}
