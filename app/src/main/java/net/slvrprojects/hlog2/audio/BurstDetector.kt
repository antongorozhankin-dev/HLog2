package net.slvrprojects.hlog2.audio

/**
 * Energy based speech burst detector (temporary VAD).
 *
 * Consumes 20 ms frame levels in dBFS, tracks the noise floor and reports
 * speech bursts with wall clock timestamps. It exists so the capture pipeline
 * can already record dataset samples before the callsign model is trained.
 */
class BurstDetector(
    private val frameMs: Int = 20,
    private val thresholdDb: Float = 8f,
    private val warmupFrames: Int = 3,
    private val hangoverMs: Int = 400,
    private val minDurationMs: Int = 300,
    private val maxDurationMs: Int = 8000,
) {

    data class Burst(
        val startUtcMs: Long,
        val endUtcMs: Long,
        val peakDb: Float,
        val meanDb: Float,
    ) {
        val durationMs: Long get() = endUtcMs - startUtcMs
    }

    var noiseFloorDb: Float = -95f
        private set

    var isVoiced: Boolean = false
        private set

    private var floorInitialised = false
    private var inBurst = false
    private var startMs = 0L
    private var lastVoiceMs = 0L
    private var voicedRun = 0
    private var peakDb = -120f
    private var sumDb = 0.0
    private var frames = 0

    fun onLevel(levelDb: Float, timestampMs: Long): Burst? {
        updateNoiseFloor(levelDb)

        val voiced = levelDb > noiseFloorDb + thresholdDb
        isVoiced = voiced

        if (voiced) {
            voicedRun++
            if (voicedRun == 1) peakDb = levelDb
            if (levelDb > peakDb) peakDb = levelDb
        } else {
            voicedRun = 0
        }

        if (!inBurst) {
            if (voicedRun < warmupFrames) return null
            inBurst = true
            startMs = timestampMs - (voicedRun - 1).toLong() * frameMs
            lastVoiceMs = timestampMs
            sumDb = levelDb.toDouble()
            frames = 1
            return null
        }

        if (voiced) {
            lastVoiceMs = timestampMs
            sumDb += levelDb
            frames++
        }

        val duration = lastVoiceMs - startMs
        val silence = timestampMs - lastVoiceMs
        if (duration < maxDurationMs && silence < hangoverMs) return null

        val mean = if (frames > 0) (sumDb / frames).toFloat() else peakDb
        val burst = if (duration >= minDurationMs) {
            Burst(startUtcMs = startMs, endUtcMs = lastVoiceMs, peakDb = peakDb, meanDb = mean)
        } else {
            null
        }
        inBurst = false
        voicedRun = 0
        peakDb = -120f
        sumDb = 0.0
        frames = 0
        return burst
    }

    fun reset() {
        floorInitialised = false
        noiseFloorDb = -95f
        isVoiced = false
        inBurst = false
        voicedRun = 0
        peakDb = -120f
        sumDb = 0.0
        frames = 0
    }

    private fun updateNoiseFloor(levelDb: Float) {
        if (!floorInitialised) {
            noiseFloorDb = levelDb
            floorInitialised = true
            return
        }
        // Fast to follow silence, slow to creep up during speech.
        val rate = if (levelDb < noiseFloorDb) 0.05f else 0.002f
        noiseFloorDb = (noiseFloorDb + (levelDb - noiseFloorDb) * rate).coerceIn(-100f, -20f)
    }
}
