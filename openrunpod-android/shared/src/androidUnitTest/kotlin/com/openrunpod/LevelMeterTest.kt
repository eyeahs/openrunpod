package com.openrunpod

import com.openrunpod.algo.LevelFace
import com.openrunpod.algo.LevelMeter
import com.openrunpod.algo.LevelReading
import com.openrunpod.algo.LevelZero
import com.openrunpod.algo.PodAutoCalibrationGate
import com.openrunpod.algo.levelGradePercent
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class LevelMeterTest {
    private val g = 9.81

    @Test fun flatShowsBothAxesAndHandlesFaceDown() {
        for (z in listOf(g, -g)) {
            val reading = LevelMeter().update(0.5, -0.3, z, 0)!!
            assertTrue(reading.flat)
            assertEquals(if (z > 0) LevelFace.FACE_UP else LevelFace.FACE_DOWN, reading.face)
            assertEquals(Math.toDegrees(kotlin.math.atan2(0.5, g)), reading.x, 1e-9)
            assertEquals(Math.toDegrees(kotlin.math.atan2(-0.3, g)), reading.y, 1e-9)
        }
    }

    @Test fun eachEdgeMeasuresOnlyItsSupportingAxis() {
        val angle = Math.toRadians(3.0)
        for (sign in listOf(-1, 1)) {
            val xFace = LevelMeter().update(sign * g * cos(angle), g * sin(angle), 0.0, 0)!!
            assertFalse(xFace.flat)
            assertEquals(if (sign > 0) LevelFace.LEFT else LevelFace.RIGHT, xFace.face)
            assertEquals(0.0, xFace.x, 0.0)
            assertEquals(3.0, xFace.y, 1e-9)
            val yFace = LevelMeter().update(g * sin(angle), sign * g * cos(angle), 0.0, 0)!!
            assertEquals(if (sign > 0) LevelFace.BOTTOM else LevelFace.TOP, yFace.face)
            assertEquals(3.0, yFace.x, 1e-9)
            assertEquals(0.0, yFace.y, 0.0)
        }
        val leaned = LevelMeter().update(g * cos(angle) * 0.9, g * sin(angle) * 0.9, 4.0, 0)!!
        assertEquals(3.0, leaned.y, 1e-9)
    }

    @Test fun rotationRemapsBothAxesAndSingleAxisWithoutLosingCalibration() {
        val flat = LevelReading(LevelFace.FACE_UP, 2.0, 3.0)
        assertEquals(2.0 to 3.0, flat.screen(0))
        assertEquals(3.0 to -2.0, flat.screen(1))
        assertEquals(-2.0 to -3.0, flat.screen(2))
        assertEquals(-3.0 to 2.0, flat.screen(3))
        val left = LevelReading(LevelFace.LEFT, 0.0, 3.0)
        assertEquals(listOf(3.0, 3.0, -3.0, -3.0), (0..3).map(left::edgeAngle))
        val bottom = LevelReading(LevelFace.BOTTOM, 3.0, 0.0)
        assertEquals(listOf(3.0, -3.0, -3.0, 3.0), (0..3).map(bottom::edgeAngle))
        for (rotation in 0..3) assertEquals(0.0, left.corrected(LevelZero(0.0, 3.0)).edgeAngle(rotation), 0.0)
    }

    @Test fun modeHasHysteresisAndUsesUncalibratedGravity() {
        val meter = LevelMeter()
        fun sample(zRatio: Double, t: Long) = meter.update(g * kotlin.math.sqrt(1 - zRatio * zRatio), 0.0, g * zRatio, t)!!
        assertTrue(sample(1.0, 0).flat)
        assertTrue(sample(0.7, 40).flat)
        assertFalse(sample(0.6, 80).flat)
        assertFalse(sample(0.7, 120).flat)
        assertTrue(sample(0.8, 160).flat)
    }

    @Test fun calibrationRequiresOneSecondAndOnlyCapturesActiveEdgeAxis() {
        val meter = LevelMeter()
        for (t in 0L..960L step 40) meter.update(g, 0.2, 0.0, t)
        assertNull(meter.calibration())
        val raw = meter.update(g, 0.2, 0.0, 1000)!!
        val zero = meter.calibration()!!
        assertEquals(0.0, zero.x, 0.0)
        assertEquals(raw.y, zero.y, 1e-9)
        assertEquals(0.0, raw.corrected(zero).y, 1e-9)
        meter.update(0.0, g, 0.0, 1040)
        assertNull(meter.calibration())
    }

    @Test fun movementInvalidSamplesAndSensorGapsCannotBeCalibrated() {
        val meter = LevelMeter()
        for (t in 0L..1200L step 40) meter.update(if (t % 80 == 0L) 0.1 else -0.1, 0.0, g, t)
        assertNull(meter.calibration())
        for (t in 1240L..2480L step 40) meter.update(0.0, 0.0, g, t)
        assertNotNull(meter.calibration())
        meter.update(0.0, 0.0, g, 3000)
        assertNull(meter.calibration())
        for (t in 3040L..4240L step 40) meter.update(0.0, 0.0, g, t)
        assertNotNull(meter.calibration())
        assertNull(meter.update(Double.NaN, 0.0, g, 4280))
        assertNull(meter.calibration())
        assertNull(meter.update(0.0, 0.0, 0.0, 4320))
    }

    @Test fun percentUsesTangentAndPreservesSign() {
        assertEquals(0.0, levelGradePercent(0.0), 0.0)
        assertEquals(100.0, levelGradePercent(45.0), 1e-9)
        assertEquals(0.872686779, levelGradePercent(0.5), 1e-9)
        assertEquals(-levelGradePercent(3.0), levelGradePercent(-3.0), 1e-9)
    }

    @Test fun podAutoCalibrationRequiresThreeContinuousSecondsWithBothAxesInRange() {
        val gate = PodAutoCalibrationGate()
        val level = LevelReading(LevelFace.FACE_UP, 0.1, -0.1)
        for (time in 100L..3000L step 100) {
            assertEquals(time - 100L, gate.update(level, time))
        }
        assertEquals(3_000L, gate.update(level, 3_100L))

        assertEquals(0L, gate.update(level.copy(y = -0.10001), 3_200L))
        assertEquals(0L, gate.update(level, 3_300L))
        assertEquals(100L, gate.update(level, 3_400L))
        assertEquals(0L, gate.update(level.copy(x = 0.10001), 3_500L))
        assertEquals(0L, gate.update(level, 3_600L))
    }

    @Test fun missingSensorEventsAndFaceDownResetPodAutoCalibration() {
        val gate = PodAutoCalibrationGate()
        val level = LevelReading(LevelFace.FACE_UP, 0.0, 0.0)
        assertEquals(0L, gate.update(level, 100L))
        assertEquals(200L, gate.update(level, 300L))
        assertEquals(0L, gate.update(level, 700L))
        assertEquals(100L, gate.update(level, 800L))
        assertEquals(0L, gate.update(level.copy(face = LevelFace.FACE_DOWN), 900L))
        assertEquals(0L, gate.update(level, 1_000L))
        assertEquals(0L, gate.update(null, 1_100L))
        assertEquals(0L, gate.update(level, 1_200L))
    }
}
