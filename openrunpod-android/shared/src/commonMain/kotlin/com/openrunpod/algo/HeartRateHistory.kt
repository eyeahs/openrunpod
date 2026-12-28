package com.openrunpod.algo

data class HeartRateReading(
    val timestampMs: Long,
    val elapsedMs: Long,
    val bpm: Int?,
    val sensorContact: Boolean? = null,
)

/** 그래프는 최근 2분만 유지한다. null BPM은 연결 끊김/접촉 불량 구간이다. */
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
