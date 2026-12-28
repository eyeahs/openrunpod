package com.openrunpod.algo

data class HeartRateReading(
    val timestampMs: Long,
    val elapsedMs: Long,
    val bpm: Int?,
    val sensorContact: Boolean? = null,
)

/** Keep two minutes of chart history. A null BPM indicates a disconnect or poor contact. */
class HeartRateHistory {
    var snapshot: List<HeartRateReading> = emptyList()
        private set

    fun add(reading: HeartRateReading) {
        snapshot = (snapshot + reading).filter { it.elapsedMs >= reading.elapsedMs - WINDOW_MS }.takeLast(MAX_POINTS)
    }

    fun clear() {
        snapshot = emptyList()
    }

    companion object {
        const val WINDOW_MS = 120_000L
        const val MAX_POINTS = 600
        const val STALE_MS = 5_000L
    }
}
