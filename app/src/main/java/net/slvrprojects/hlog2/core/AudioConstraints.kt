package net.slvrprojects.hlog2.core

/** Audio and pipeline constants shared by the capture, storage and UI layers. */
object AudioConstraints {
    const val SAMPLE_RATE = 16000
    const val FRAME_MS = 20
    const val RING_SECONDS = 60

    /** Continuous recording is split into parts of this length. */
    const val SESSION_CHUNK_MS = 5 * 60 * 1000
}
