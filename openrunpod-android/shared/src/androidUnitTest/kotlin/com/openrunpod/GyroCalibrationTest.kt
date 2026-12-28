package com.openrunpod

import com.openrunpod.algo.AccelCalibrator
import com.openrunpod.algo.GyroCalibration
import com.openrunpod.algo.GyroCalibrator
import com.openrunpod.algo.GyroRotationCollector
import com.openrunpod.algo.ImuSample
import com.openrunpod.algo.Quat
import com.openrunpod.algo.Vec3
import com.openrunpod.data.Prefs
import com.openrunpod.ui.guidedPodTurn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.acos
import kotlin.random.Random

class GyroCalibrationTest {
    private val known = GyroCalibration(
        Vec3(0.025, -0.018, 0.014),
        Vec3(1.04, 0.016, -0.024),
        Vec3(-0.015, 0.97, 0.018),
        Vec3(0.023, -0.017, 1.025),
    )

    @Test
    fun rotationCollectionRecoversMatrixAndPersistsIt() {
        val input = collect(singleAxis = false)
        assertTrue(input.rotations.size >= GyroRotationCollector.MIN_ROTATIONS)
        val result = GyroCalibrator.fit(input)
        assertNotNull(result.message, result.calibration)
        val found = checkNotNull(result.calibration)
        assertTrue((known.bias - found.bias).norm() < 1e-6)
        assertTrue((known.x - found.x).norm() < 0.005)
        assertTrue((known.y - found.y).norm() < 0.005)
        assertTrue((known.z - found.z).norm() < 0.005)

        val memory = MemoryPreferences()
        Prefs(memory).gyroCalibration = found
        assertEquals(found, Prefs(memory).gyroCalibration)
    }

    @Test
    fun manyRotationsAroundOneAxisCannotCalibrateAllAxes() {
        val input = collect(singleAxis = true)
        assertTrue(input.rotations.size >= GyroRotationCollector.MIN_ROTATIONS)
        assertNull(GyroCalibrator.fit(input).calibration)
    }

    @Test
    fun guidedRotationsSupplyEnoughDifferentAxesToValidate() {
        val collector = GyroRotationCollector()
        val dt = 0.005
        var attitude = Quat.IDENTITY
        var index = 0L
        fun push(rate: Vec3) {
            val gravity = attitude.conjugate().rotate(Vec3.EZ) * AccelCalibrator.G
            collector.push(ImuSample(index++, rate, gravity, false), dt)
            attitude = attitude.integrate(rate, dt)
        }
        repeat(220) { push(Vec3.ZERO) }
        fun rotateAndRest(step: Int) {
            val start = attitude.conjugate().rotate(Vec3.EZ)
            val turn = guidedPodTurn(start, step)
            val angle = acos(start.dot(turn.targetUp).coerceIn(-1.0, 1.0))
            assertEquals(Math.toDegrees(angle), turn.degrees.toDouble(), 0.5)
            val rate = turn.targetUp.cross(start).normalized() * (angle / (160 * dt))
            repeat(160) { push(rate) }
            repeat(220) { push(Vec3.ZERO) }
        }
        repeat(GyroRotationCollector.MIN_ROTATIONS) { step ->
            rotateAndRest(step)
            assertEquals(step + 1, collector.size)
        }
        assertTrue(collector.targetReached)
        rotateAndRest(collector.size)
        assertEquals(16, collector.size)
        val result = GyroCalibrator.fit(collector.snapshot())
        assertNotNull(result.message, result.calibration)

        collector.collectMore()
        repeat(220) { push(Vec3.ZERO) }
        repeat(GyroRotationCollector.EXTRA_ROTATIONS + 1) { rotateAndRest(GyroRotationCollector.MIN_ROTATIONS + it) }
        assertTrue(collector.targetReached)
        assertEquals(20, collector.size)
    }

    private fun collect(singleAxis: Boolean): com.openrunpod.algo.GyroCalibrationInput {
        val collector = GyroRotationCollector(initialTarget = 30)
        val random = Random(14)
        val dt = 0.005
        var index = 0L
        var attitude = Quat.IDENTITY
        fun push(unbiased: Vec3) {
            val gravity = attitude.conjugate().rotate(Vec3.EZ) * AccelCalibrator.G
            collector.push(ImuSample(index++, unbiased + known.bias, gravity, false), dt)
            attitude = attitude.integrate(known.apply(unbiased + known.bias), dt)
        }
        repeat(220) { push(Vec3.ZERO) }
        repeat(30) {
            val axis = if (singleAxis) Vec3(1.0, 0.0, 0.0) else Vec3(
                random.nextDouble(-1.0, 1.0), random.nextDouble(-1.0, 1.0), random.nextDouble(-1.0, 1.0),
            ).normalized()
            repeat(160) { push(axis * 1.4) }
            repeat(220) { push(Vec3.ZERO) }
        }
        return collector.snapshot()
    }
}
