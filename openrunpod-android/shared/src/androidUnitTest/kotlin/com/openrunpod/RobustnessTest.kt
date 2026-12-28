package com.openrunpod

import com.openrunpod.algo.AccelPoseCollector
import com.openrunpod.algo.ImuSample
import com.openrunpod.algo.Stride
import com.openrunpod.algo.StrideEstimator
import com.openrunpod.algo.StrideTrajectory
import com.openrunpod.algo.Vec3
import com.openrunpod.ml.LinearModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** Exercise stationary periods, restarts, large sensor offsets and inputs outside the training range. */
class RobustnessTest {
    private fun still(
        i: Long,
        rnd: Random,
        gyroBias: Vec3 = Vec3(0.01, 0.0, 0.0),
    ) = ImuSample(
        i,
        gyroBias + Vec3(rnd.nextGaussian(), rnd.nextGaussian(), rnd.nextGaussian()) * 0.003,
        Vec3(0.0, 0.0, Sim.G) + Vec3(rnd.nextGaussian(), rnd.nextGaussian(), rnd.nextGaussian()) * 0.02,
        false,
    )

    @Test
    fun bufferStaysBoundedWhileStill() {
        // A connected pod left on a desk used to accumulate 120,000 samples in five minutes.
        val est = StrideEstimator()
        val rnd = Random(1)
        var max = 0
        for (i in 0 until 833L * 300) {
            est.push(still(i, rnd), 1 / 833.0)
            max = maxOf(max, est.bufferedSamples)
        }
        assertTrue("buffer $max", max < 833 * 3)
        // Learn gyro bias during a long stationary interval.
        assertEquals(0.01, est.gyroBias.x, 0.002)
    }

    @Test
    fun runStopRunKeepsWorking() {
        val est = StrideEstimator()
        val rnd = Random(2)
        var idx = 0L
        val counts = ArrayList<Int>()
        val speeds = ArrayList<Double>()
        repeat(3) {
            val st = ArrayList<com.openrunpod.algo.Stride>()
            Sim.samples(Sim.Cfg(10 / 3.6, seconds = 20.0, startIndex = idx, seed = it + 3L)).forEach { s ->
                est.push(s, 1 / 833.0)?.let(st::add)
                idx = s.index + 1
            }
            repeat(833 * 20) { est.push(still(idx++, rnd), 1 / 833.0) }
            counts += st.size
            speeds += st.drop(2).let { u -> u.sumOf { it.lengthM } / u.sumOf { it.timeSec } * 3.6 }
            assertTrue(est.bufferedSamples < 833 * 3)
        }
        println("run-stop-run strides $counts speeds $speeds")
        counts.forEach { assertTrue(it >= 24) }
        speeds.forEach { assertEquals(10.0, it, 0.1) }
    }

    @Test
    fun shortContactRequiresRepeatedStrideIntervalsAndLeavesContactTimeUnknown() {
        val config = Sim.Cfg(speedMps = 2.5, cadenceSpm = 176.0, seconds = 10.0)
        val strict = StrideEstimator(StrideEstimator.Config(minRunSamples = 4))
        val trajectories = mutableListOf<StrideTrajectory>()
        val detector = StrideEstimator(onTrajectory = trajectories::add)
        val accepted = mutableListOf<Stride>()
        val dt = 1.0 / config.odrHz
        Sim.samples(config).forEach { sample ->
            val vibration = if (sample.index % 2L == 0L) 2.0 else -2.0
            val noisy = ImuSample(sample.index, sample.gyro + Vec3(vibration, 0.0, 0.0), sample.acc, false)
            assertNull(strict.push(noisy, dt))
            val stride = detector.push(noisy, dt)
            if (sample.index * dt < 2.0) assertNull(stride)
            stride?.let(accepted::add)
        }
        assertTrue(accepted.size >= 8)
        assertEquals(88.0, 60.0 * accepted.size / accepted.sumOf { it.timeSec }, 3.0)
        assertTrue(accepted.all { it.groundContactMs == null })
        assertEquals(accepted, trajectories.map { it.stride })
    }

    @Test
    fun accelPoseDetectionToleratesLargeGyroOffset() {
        // Detect rest even with a gyro offset of 10 °/s, the specified maximum.
        val col = AccelPoseCollector(833.0)
        val rnd = Random(4)
        val bias = Vec3(Math.toRadians(10.0), Math.toRadians(-8.0), Math.toRadians(5.0))
        for (i in 0 until 833L * 3) col.push(still(i, rnd).acc, still(i, rnd, bias).gyro)
        // Exclude pickup motion from the average.
        repeat(300) { col.push(Vec3(3.0, 3.0, Sim.G + 3.0), bias + Vec3(1.0, 0.0, 0.0)) }
        assertEquals(1, col.poses.size)
        assertEquals("+Z", col.poses[0].face)
        assertEquals(0.0, (col.poses[0].meanAcc - Vec3(0.0, 0.0, Sim.G)).norm(), 0.005)
    }

    @Test
    fun mlClampsOutOfRangeAuxFeatures() {
        // Extrapolate feature 0 and clamp the auxiliary feature 1 to ±4σ.
        val m =
            LinearModel(mean = doubleArrayOf(3.0, 0.0), std = doubleArrayOf(1.0, 0.01), weights = doubleArrayOf(1.0, 0.05), intercept = 3.0)
        assertEquals(3.0 + 5.0 + 0.05 * 4, m.predict(doubleArrayOf(8.0, 0.12), clampFrom = 1), 1e-9) // Clamp 0.12 from 12σ to 4σ.
        assertEquals(3.0 + 5.0 + 0.05 * 12, m.predict(doubleArrayOf(8.0, 0.12)), 1e-9) // Without clamping
        assertEquals(m.predict(doubleArrayOf(3.5, 0.02)), m.predict(doubleArrayOf(3.5, 0.02), clampFrom = 1), 1e-12) // Values in range are unchanged.
    }
}
