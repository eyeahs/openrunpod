package com.openrunpod.algo

import com.openrunpod.ui.localized

import kotlin.math.abs

internal const val TRACK_DISTANCE_M = 100.0
internal const val TRACK_MAX_MS = 120_000L
internal val VALID_TRACK_FACTOR = 0.5..2.0

internal data class TrackStride(val endMs: Long, val durationMs: Long, val distanceM: Double)

data class TrackCalibrationResult(
    val durationMs: Long,
    val podDistanceM: Double,
    val strideCount: Int,
) {
    val factor get() = TRACK_DISTANCE_M / podDistanceM
}

internal fun calibrateTrack(startMs: Long, endMs: Long, strides: List<TrackStride>): TrackCalibrationResult {
    val durationMs = endMs - startMs
    require(durationMs in 8_000..TRACK_MAX_MS) { localized("100m 구간의 시작과 도착을 다시 확인하세요.", "Check the start and finish points of the 100 m segment.") }
    var coveredMs = 0L
    var coveredUntil = startMs
    var distanceM = 0.0
    var count = 0
    for (stride in strides.sortedBy { it.endMs }) {
        if (stride.durationMs <= 0 || !stride.distanceM.isFinite() || stride.distanceM <= 0) continue
        val from = maxOf(startMs, stride.endMs - stride.durationMs)
        val to = minOf(endMs, stride.endMs)
        if (to <= from) continue
        coveredMs += (to - maxOf(from, coveredUntil)).coerceAtLeast(0)
        coveredUntil = maxOf(coveredUntil, to)
        distanceM += stride.distanceM * (to - from) / stride.durationMs
        count++
    }
    require(count >= 8 && coveredMs >= durationMs * 0.9) {
        localized("풋팟 데이터가 부족해요. 일정한 페이스로 결승선을 지난 뒤에도 잠시 달려 주세요.", "More pod data is needed. Keep running at a steady pace briefly past the finish.")
    }
    return TrackCalibrationResult(durationMs, distanceM, count).also {
        require(it.factor in VALID_TRACK_FACTOR) { localized("풋팟 거리 오차가 너무 커요. 장착 상태와 100m 표식을 확인하세요.", "Distance error is too large. Check the pod mount and the 100 m markers.") }
    }
}

internal data class TrackGpsSpeed(val timeMs: Long, val speedMps: Double)

/** Interpolate device-reported speed at the markers and integrate only the covered interval. */
internal fun trackGpsDistance(startMs: Long, endMs: Long, samples: List<TrackGpsSpeed>): Double? {
    if (endMs <= startMs) return null
    var distanceM = 0.0
    var coveredUntil = startMs
    for ((a, b) in samples.sortedBy { it.timeMs }.zipWithNext()) {
        val from = maxOf(a.timeMs, startMs)
        val to = minOf(b.timeMs, endMs)
        if (to <= from) continue
        val dt = b.timeMs - a.timeMs
        if (dt > 3_000 || from != coveredUntil) return null
        val change = b.speedMps - a.speedMps
        val atStart = a.speedMps + change * (from - a.timeMs) / dt
        val atEnd = a.speedMps + change * (to - a.timeMs) / dt
        distanceM += (atStart + atEnd) * 0.5 * (to - from) / 1000
        coveredUntil = to
    }
    return distanceM.takeIf { coveredUntil == endMs && it.isFinite() }
}

internal fun isTrackGnssHighBand(hz: Float) = abs(hz - 1575.42e6) < 2e6
internal fun isTrackGnssLowBand(hz: Float) = abs(hz - 1176.45e6) < 2e6
