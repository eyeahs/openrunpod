package com.openrunpod

import com.openrunpod.algo.ContactEnergyWindow
import com.openrunpod.algo.ImuSample
import com.openrunpod.algo.Stride
import com.openrunpod.algo.StrideEstimator
import com.openrunpod.algo.StrideTrajectory
import com.openrunpod.algo.TrajectoryHistory
import com.openrunpod.algo.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrajectoryTest {
    @Test
    fun contactEnergyMatchesAFullScanEvenWhenBiasAndGravityChange() {
        val size = StrideEstimator.Config().windowSamples
        val rolling = ContactEnergyWindow(size)
        val cfg = Sim.Cfg(speedMps = 3.0, seconds = 6.0)
        val recent = ArrayDeque<ImuSample>()
        Sim.samples(cfg).forEach { sample ->
            if (sample.index == 950L) {
                rolling.reset()
                recent.clear()
            }
            rolling.push(sample)
            recent.addLast(sample)
            if (recent.size > size) recent.removeFirst()
            assertEquals(recent.size == size, rolling.full)
            if (rolling.full) {
                val bias = if (sample.index < 500) Vec3.ZERO else Vec3(0.015, -0.02, 0.03)
                val gravity = if (sample.index < 1_000) 9.80665 else 9.75
                val gyro = recent.sumOf {
                    val v = it.gyro - bias
                    v.dot(v)
                }
                val acc = recent.sumOf {
                    val v = it.acc.norm() - gravity
                    v * v
                }
                val expected = gyro / (size * 1.2 * 1.2) + acc / (size * 3.0 * 3.0)
                assertEquals(expected, rolling.energy(bias, gravity, 1.2, 3.0), 1e-9)
            }
        }
    }

    @Test
    fun capturingTrajectoryDoesNotChangeStrideEstimatesAndEndpointMatchesDisplacement() {
        val trajectories = ArrayList<StrideTrajectory>()
        val captured = StrideEstimator(onTrajectory = trajectories::add)
        val original = StrideEstimator()
        val withCapture = ArrayList<Stride>()
        val withoutCapture = ArrayList<Stride>()
        val cfg = Sim.Cfg(speedMps = 3.0, seconds = 12.0, gradePct = 4.0)
        Sim.samples(cfg).forEach {
            captured.push(it, 1.0 / cfg.odrHz)?.let(withCapture::add)
            original.push(it, 1.0 / cfg.odrHz)?.let(withoutCapture::add)
        }
        assertTrue(trajectories.size > 10)
        assertEquals(withoutCapture, withCapture)
        assertEquals(withCapture.size, trajectories.size)
        val lift =
            trajectories
                .drop(5)
                .map { trajectory ->
                    val end = trajectory.points.last()
                    trajectory.points.maxOf { it.z - end.z * it.x / end.x }
                }.average()
        assertEquals("synthetic foot lift", 0.12, lift, 0.02)
        trajectories.forEach { trajectory ->
            assertEquals(Vec3.ZERO, trajectory.points.first())
            val end = trajectory.points.last()
            assertEquals(trajectory.stride.horizM, end.x, 1e-10)
            assertEquals(0.0, end.y, 1e-10)
            assertEquals(trajectory.stride.vertM, end.z, 1e-10)
            assertTrue(trajectory.points.all { it.x.isFinite() && it.y.isFinite() && it.z.isFinite() })
        }
    }

    @Test
    fun captureCanBeDisabledOutsideRecording() {
        val trajectories = ArrayList<StrideTrajectory>()
        val estimator = StrideEstimator(onTrajectory = trajectories::add).apply { captureTrajectory = false }
        val cfg = Sim.Cfg(speedMps = 3.0, seconds = 5.0)
        Sim.samples(cfg).forEach { estimator.push(it, 1.0 / cfg.odrHz) }
        assertTrue(trajectories.isEmpty())
    }

    @Test
    fun historyIsBoundedAndKeepsBothEndpoints() {
        val history = TrajectoryHistory()
        val stride = Stride(0, 300, 0.75, 1.8, 1.8, 0.0, 5.0, 1.0, 0.0, 0.0, 0.2)
        val points = List(301) { Vec3(it * 0.006, 0.0, 0.0) }
        repeat(20) { history.add(StrideTrajectory(stride.copy(startIndex = it.toLong()), points)) }
        assertEquals(TrajectoryHistory.MAX_STRIDES, history.snapshot.size)
        assertEquals(
            12L,
            history.snapshot
                .first()
                .stride.startIndex,
        )
        history.snapshot.forEach {
            assertEquals(TrajectoryHistory.MAX_POINTS, it.points.size)
            assertEquals(points.first(), it.points.first())
            assertEquals(points.last(), it.points.last())
        }
        history.clear()
        assertTrue(history.snapshot.isEmpty())
    }

    @Test
    fun plotBoundsDoNotShrinkWhenOldStridesFadeOrTrackingBrieflyStops() {
        val history = TrajectoryHistory()
        val stride = Stride(0, 300, 0.75, 1.8, 1.8, 0.0, 5.0, 1.0, 0.0, 0.0, 0.2)
        val long = StrideTrajectory(stride, listOf(Vec3.ZERO, Vec3(-0.16, 0.0, 0.43), Vec3(1.8, 0.0, -0.14)))
        val short = StrideTrajectory(stride, listOf(Vec3.ZERO, Vec3(0.5, 0.0, 0.14)))
        val initial = history.plotBounds
        history.add(long)
        val expanded = history.plotBounds
        assertEquals(-0.16, expanded.minX, 0.0)
        assertEquals(1.8, expanded.maxX, 0.0)
        assertEquals(-0.14, expanded.minZ, 0.0)
        assertEquals(0.43, expanded.maxZ, 0.0)

        repeat(TrajectoryHistory.MAX_STRIDES) { history.add(short) }
        assertTrue(long !in history.snapshot)
        assertEquals(expanded, history.plotBounds)
        history.clear(resetScale = false)
        assertTrue(history.snapshot.isEmpty())
        assertEquals(expanded, history.plotBounds)
        history.clear()
        assertEquals(initial, history.plotBounds)
    }

    @Test
    fun asymmetricContactUsesInteriorQuietWindowForStrideAnchor() {
        val cfg = Sim.Cfg(
            speedMps = 3.0, cadenceSpm = 150.0, seconds = 9.0, odrHz = 400.0, stanceSec = 0.20,
            strideJitter = 0.0, accNoise = 0.0, gyroNoise = 0.0, gyroBias = Vec3.ZERO,
        )
        val estimator = StrideEstimator(StrideEstimator.Config(windowSamples = 9))
        val strides = Sim.samples(cfg).mapNotNull { sample ->
            val phase = sample.index % 320
            val disturbedContact = phase < 80 && phase !in 52L..68L
            val sampleForEstimator = if (disturbedContact) {
                val oscillation = if (phase % 2 == 0L) 0.75 else -0.75
                ImuSample(sample.index, Vec3(oscillation, 0.0, 0.0), sample.acc, sample.saturated)
            } else sample
            estimator.push(sampleForEstimator, 1.0 / cfg.odrHz)
        }.toList()

        assertTrue(strides.size >= 8)
        assertTrue(strides.all { it.endIndex % 320 in 52L..68L })
        assertEquals(3.0, strides.map(Stride::zuptSpeed).average(), 0.10)
    }

    @Test
    fun missingSamplesNeverProduceATrajectoryAcrossTheGap() {
        val trajectories = ArrayList<StrideTrajectory>()
        val estimator = StrideEstimator(onTrajectory = trajectories::add)
        val cfg = Sim.Cfg(speedMps = 3.0, seconds = 10.0)
        val missing = 1700L..1800L
        Sim.samples(cfg).filter { it.index !in missing }.forEach { estimator.push(it, 1.0 / cfg.odrHz) }
        assertTrue(trajectories.isNotEmpty())
        assertTrue(trajectories.none { it.stride.startIndex < missing.first && it.stride.endIndex > missing.last })
    }
}
