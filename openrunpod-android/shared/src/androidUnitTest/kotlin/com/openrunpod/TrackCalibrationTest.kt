package com.openrunpod

import com.openrunpod.algo.TrackGpsSpeed
import com.openrunpod.algo.TrackStride
import com.openrunpod.algo.calibrateTrack
import com.openrunpod.algo.trackGpsDistance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackCalibrationTest {
    @Test
    fun clipsStridesAtBothMarkers() {
        val strides = (1L..22L).map { TrackStride(it * 1_000, 1_000, 4.0) }
        val result = calibrateTrack(500, 20_500, strides)
        assertEquals(80.0, result.podDistanceM, 1e-9)
        assertEquals(1.25, result.factor, 1e-9)
        assertEquals(21, result.strideCount)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsRunWithMissingFootPodCoverage() {
        val strides = (1L..12L).map { TrackStride(it * 1_000, 1_000, 5.0) }
        calibrateTrack(0, 20_000, strides)
    }

    @Test
    fun interpolatesGnssSpeedAtMarkersAndRejectsGaps() {
        val speeds = listOf(TrackGpsSpeed(0, 2.0), TrackGpsSpeed(2_000, 4.0), TrackGpsSpeed(4_000, 6.0))
        assertEquals(8.0, trackGpsDistance(1_000, 3_000, speeds)!!, 1e-9)
        assertNull(trackGpsDistance(1_000, 3_000, listOf(speeds.first(), speeds.last())))
        assertNull(trackGpsDistance(1_000, 4_001, speeds))
    }
}
