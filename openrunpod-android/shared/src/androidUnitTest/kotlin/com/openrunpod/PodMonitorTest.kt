package com.openrunpod

import com.openrunpod.algo.ImuSample
import com.openrunpod.algo.Quat
import com.openrunpod.algo.Vec3
import com.openrunpod.pipeline.PodMonitor
import com.openrunpod.pipeline.PodZeroCalibration
import com.openrunpod.pipeline.PodZeroStatus
import com.openrunpod.pipeline.RawImuRow
import com.openrunpod.protocol.ImuConverter
import com.openrunpod.protocol.PodProtocol
import com.openrunpod.ui.motionAxisLimitCm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class PodMonitorTest {
    @Test
    fun levelCalibrationCompletesWithoutRunningTrajectoryTracking() {
        val zero = PodZeroCalibration()
        val rest = ImuSample(0L, Vec3.ZERO, Vec3.EZ * 9.80665, saturated = false)
        zero.awaitHardware()
        zero.hardwareResult(applied = true, receivedAtMs = 1_000L)

        repeat(100) { assertEquals(null, zero.push(rest, 0.01, 999L)) }
        assertEquals(PodZeroStatus.Collecting, zero.status)
        repeat(64) { assertEquals(null, zero.push(rest, 0.01, 1_000L)) }
        assertEquals(rest.acc.z, checkNotNull(zero.push(rest, 0.01, 1_000L)).acc.z, 1e-10)
        assertEquals(PodZeroStatus.Applied, zero.status)
    }

    @Test
    fun smoothMotionProducesXyzDisplacementWithoutSteps() {
        val monitor = PodMonitor()
        val raw = ShortArray(6)
        val gravity = Vec3(0.0, 0.0, 9.80665)
        repeat(30) { monitor.push(ImuSample(it.toLong(), Vec3.ZERO, gravity, saturated = false), raw, 0, 0.01) }

        val acceleration = Vec3(0.5, 0.25, 1.0)
        repeat(50) {
            monitor.push(ImuSample(it + 30L, Vec3.ZERO, gravity + acceleration, saturated = false), raw, 0, 0.01)
        }
        val snapshot = monitor.snapshot(510)
        val path = requireNotNull(snapshot.trail).points
        assertEquals(Vec3.ZERO, path.first().position)
        val displacement = path.last().position
        assertEquals(0.5 * acceleration.x * 0.5 * 0.5, displacement.x, 1e-9)
        assertEquals(displacement.x / 2.0, displacement.y, 1e-9)
        assertEquals(displacement.x * 2.0, displacement.z, 1e-9)
        assertEquals(0.55f, path.first().ageSeconds, 0.011f)
        assertEquals(0f, path.last().ageSeconds, 0f)
        assertTrue(path.zipWithNext().all { (older, newer) -> older.ageSeconds > newer.ageSeconds })
        assertEquals(10, motionAxisLimitCm(snapshot.peakYMetres))
        assertEquals(20, motionAxisLimitCm(snapshot.peakZMetres))
    }

    @Test
    fun sampleGapPreservesLastTrailUntilThePodIsStillAgain() {
        val monitor = PodMonitor()
        val raw = shortArrayOf(0, 0, 0, 0, 0, 0, -11, 22, -33, 44, -55, 66)
        val gravity = Vec3(9.80665, 0.0, 0.0)
        repeat(1000) {
            monitor.push(ImuSample(it.toLong(), Vec3.ZERO, gravity, saturated = false), raw, 6, 0.01)
        }
        val before = monitor.snapshot(10_000)
        val trail = requireNotNull(before.trail)
        assertTrue(trail.points.size in 2..96)
        assertTrue(trail.points.all { it.position.norm() < 1e-9 })
        assertEquals(120, before.rawRows.size)
        assertEquals(880L, before.rawRows.first().index)
        assertEquals(RawImuRow(999, -11, 22, -33, 44, -55, 66), before.rawRows.last())

        monitor.interruptTrajectory()
        val interrupted = monitor.snapshot(10_050)
        assertTrue(interrupted.recoveringTrajectory)
        assertEquals(trail, interrupted.trail)
        assertEquals(before.rawRows, interrupted.rawRows)

        repeat(20) {
            val moving = ImuSample(it + 1020L, Vec3.ZERO, gravity * 2.0, saturated = false)
            monitor.push(moving, raw, 6, 0.01)
        }
        assertEquals(trail, monitor.snapshot(10_250).trail)
        repeat(30) {
            monitor.push(ImuSample(it + 1040L, Vec3.ZERO, gravity, saturated = false), raw, 6, 0.01)
        }
        repeat(20) {
            monitor.push(ImuSample(it + 1070L, Vec3.ZERO, gravity * 2.0, saturated = false), raw, 6, 0.01)
        }
        val recovered = monitor.snapshot(10_750)
        assertTrue(!recovered.recoveringTrajectory)
        val recoveredTrail = requireNotNull(recovered.trail)
        assertEquals(10_750L, recoveredTrail.receivedAtMs)
        assertTrue(recoveredTrail.points.last().position.z > 0.1)
        assertEquals(20, motionAxisLimitCm(recovered.peakZMetres))

        monitor.interruptTrajectory()
        repeat(30) {
            monitor.push(ImuSample(it + 1090L, Vec3.ZERO, gravity, saturated = false), raw, 6, 0.01)
        }
        val still = monitor.snapshot(11_050)
        assertEquals(recoveredTrail.points.last().position.z, requireNotNull(still.trail).points.last().position.z, 1e-9)
        assertEquals(recovered.peakZMetres, still.peakZMetres, 0.0)

        monitor.reset()
        val reset = monitor.snapshot(11_100)
        assertEquals(null, reset.trail)
        assertTrue(reset.rawRows.isEmpty())
        assertEquals(still.peakZMetres, reset.peakZMetres, 0.0)
    }

    @Test
    fun calibratedPodHoldsZeroAndTracksATenCentimetreSlide() {
        // These samples include the gyro bias and gravity offset observed at rest.
        val baseline = listOf(
            shortArrayOf(9, -26, 17, 1, 174, 2085),
            shortArrayOf(8, -23, 16, 2, 179, 2083),
            shortArrayOf(7, -24, 16, -4, 177, 2092),
            shortArrayOf(6, -23, 16, -4, 182, 2080),
            shortArrayOf(6, -22, 16, -3, 184, 2086),
        )
        val monitor = PodMonitor()
        val converter = ImuConverter()
        val measuredUp = baseline.map { converter.sample(0, it, 0).acc }.reduce(Vec3::plus) * (1.0 / baseline.size)
        val bodyFromLevel = Quat.fromTo(measuredUp, Vec3.EZ).conjugate()
        val dt = 1.0 / 431.5
        var index = 0L
        fun feed(count: Int, accelerationY: Double = 0.0, receivedAtMs: Long = 1_000) {
            val added = bodyFromLevel.rotate(Vec3(0.0, accelerationY, 0.0))
            val rawScale = PodProtocol.ACC_G_PER_LSB * 9.80665
            val offsets = listOf(added.x, added.y, added.z).map { (it / rawScale).roundToInt() }
            repeat(count) {
                val raw = baseline[(index % baseline.size).toInt()].copyOf()
                offsets.forEachIndexed { axis, value -> raw[axis + 3] = (raw[axis + 3] + value).toShort() }
                monitor.push(converter.sample(index++, raw, 0), raw, 0, dt, receivedAtMs)
            }
        }

        monitor.awaitHardwareZero()
        feed(350, receivedAtMs = 700)
        assertEquals(PodZeroStatus.ApplyingHardware, monitor.zeroStatus)
        monitor.hardwareZeroResult(applied = true, receivedAtMs = 750)
        feed(350, receivedAtMs = 700)
        assertEquals(PodZeroStatus.Collecting, monitor.zeroStatus)
        feed(350)
        assertEquals(PodZeroStatus.Applied, monitor.zeroStatus)
        feed(420)
        val stationary = requireNotNull(monitor.snapshot(2_500).trail).points.last().position
        assertEquals(0.0, stationary.norm(), 1e-9)

        val samplesPerHalf = 155
        val duration = samplesPerHalf * dt
        val acceleration = 0.10 / (duration * duration)
        feed(samplesPerHalf, acceleration)
        feed(samplesPerHalf, -acceleration)
        feed(135)
        val moved = requireNotNull(monitor.snapshot(3_600).trail).points.last().position
        assertEquals(0.10, moved.y, 0.008)
        assertTrue(abs(moved.z) < 0.003)

        feed(1_000)
        val stopped = requireNotNull(monitor.snapshot(6_000).trail).points.last().position
        assertEquals(moved, stopped)
    }

    @Test
    fun stationaryRawSamplesRecoverEvenWithWrongGravityAndLargeEstimatedVelocity() {
        val monitor = PodMonitor()
        val converter = ImuConverter()
        val dt = 1.0 / 431.5
        val zero = shortArrayOf(6, -24, 15, 0, 0, 2048)
        val moving = shortArrayOf(6, -24, 15, 0, 200, 2100)
        val parked = listOf(
            shortArrayOf(5, -23, 14, -9, -65, 2050),
            shortArrayOf(6, -25, 15, -10, -58, 2062),
            shortArrayOf(5, -22, 14, -13, -68, 2055),
            shortArrayOf(6, -24, 14, -16, -66, 2056),
            shortArrayOf(7, -27, 14, -12, -66, 2043),
        )
        var index = 0L
        fun push(raw: ShortArray) {
            monitor.push(converter.sample(index++, raw, 0), raw, 0, dt)
        }

        repeat(350) { push(zero) }
        repeat(260) { push(moving) }
        val active = requireNotNull(monitor.snapshot(1_400).trail).points.last().position
        assertTrue(active.y > 0.05)

        repeat(2_200) { push(parked[it % parked.size]) }
        val lastHalfSecond = requireNotNull(monitor.snapshot(2_350).trail).points.takeLastWhile { it.ageSeconds < 0.5f }
        assertTrue(lastHalfSecond.size > 3)
        assertTrue("final rest positions: ${lastHalfSecond.map { it.position }}",
            lastHalfSecond.all { (it.position - lastHalfSecond.last().position).norm() < 1e-9 })

        repeat(950) { push(parked[it % parked.size]) }
        val settled = requireNotNull(monitor.snapshot(4_600).trail).points
        assertTrue(settled.all { it.position == lastHalfSecond.last().position })
    }

    @Test
    fun stationaryPodHoldsItsNewPositionWhenGyroBiasChanges() {
        val monitor = PodMonitor()
        val dt = 0.005
        val gravity = Vec3.EZ * 9.80665
        val raw = ShortArray(6)
        var index = 0L
        fun feed(count: Int, linear: Vec3 = Vec3.ZERO, gyro: Vec3 = Vec3.ZERO) {
            repeat(count) {
                monitor.push(ImuSample(index++, gyro, gravity + linear, false), raw, 0, dt)
            }
        }
        fun currentPosition() = requireNotNull(monitor.snapshot(index * 5).trail).planePoints.last().position

        feed(120)
        val acceleration = Vec3(0.0, -0.8, 0.4)
        feed(60, acceleration)
        feed(60, acceleration * -1.0)
        feed(200)
        val stopped = currentPosition()
        assertEquals(-0.072, stopped.y, 1e-6)
        assertEquals(0.036, stopped.z, 1e-6)

        val shiftedBias = Vec3(0.024, -0.010, 0.006)
        repeat(100) {
            feed(10, Vec3(0.01, -0.02, 0.02), shiftedBias)
            feed(10, Vec3(-0.01, 0.02, -0.02), shiftedBias)
            assertEquals("still at sample $index", 0.0, (currentPosition() - stopped).norm(), 0.001)
        }

        // A new movement still leaves the last stopped location in the correct direction.
        feed(60, acceleration * -1.0, shiftedBias)
        assertTrue(currentPosition().y > stopped.y + 0.03)
        feed(60, acceleration, shiftedBias)
        feed(200, gyro = shiftedBias)
        assertEquals(0.0, currentPosition().y, 0.004)
    }

    @Test
    fun briefCoastingDoesNotEraseRealMotion() {
        val monitor = PodMonitor()
        val dt = 0.01
        val raw = ShortArray(6)
        val gravity = Vec3(0.0, 0.0, 9.80665)
        var index = 0L
        fun push(accY: Double, count: Int) {
            repeat(count) {
                monitor.push(ImuSample(index++, Vec3.ZERO, gravity + Vec3(0.0, accY, 0.0), saturated = false), raw, 0, dt)
            }
        }

        push(0.0, 30)
        push(1.0, 40)
        val beforeCoast = requireNotNull(monitor.snapshot(700).trail).points.last().position
        push(0.0, 40)
        val coasting = requireNotNull(monitor.snapshot(1_100).trail).points.last().position
        assertTrue(coasting.y > beforeCoast.y)
        push(-1.0, 40)
        push(0.0, 35)
        val stopped = requireNotNull(monitor.snapshot(1_850).trail).points.last().position
        assertEquals(0.32, stopped.y, 1e-9)
    }

    @Test
    fun liveRoundTripReversesAtTenCentimetresWithoutOvershootingTheStart() {
        val monitor = PodMonitor()
        val dt = 0.01
        val gravity = Vec3.EZ * 9.80665
        val raw = ShortArray(6)
        var index = 0L
        fun push(acceleration: Double, count: Int) {
            repeat(count) {
                monitor.push(ImuSample(index++, Vec3.ZERO, gravity + Vec3(0.0, acceleration, 0.0), false), raw, 0, dt)
            }
        }
        fun path() = requireNotNull(monitor.snapshot(index * 10).trail).planePoints.map { it.position.y }

        push(0.0, 55)
        push(1.0, 20)
        push(0.0, 30)
        push(-1.0, 20)
        assertEquals(0.10, path().last(), 0.001)
        assertEquals(path().last(), path().max(), 0.001)

        push(-1.0, 20)
        assertEquals(0.08, path().last(), 0.001)
        push(0.0, 30)
        push(1.0, 20)
        val returned = path()
        assertEquals(0.0, returned.last(), 0.001)
        assertTrue(returned.all { it in -0.001..0.101 })
    }

    @Test
    fun slowRoundTripKeepsBothDirectionsDuringLowAccelerationCoasting() {
        val monitor = PodMonitor()
        val dt = 0.005
        val gravity = Vec3.EZ * 9.80665
        val raw = ShortArray(6)
        var index = 0L
        fun feed(acceleration: Double, count: Int) {
            repeat(count) {
                monitor.push(ImuSample(index++, Vec3.ZERO, gravity + Vec3(0.0, acceleration, 0.0), false), raw, 0, dt)
            }
        }
        fun currentY() = requireNotNull(monitor.snapshot(index * 5).trail).planePoints.last().position.y

        feed(0.0, 120)
        feed(0.4, 60)
        feed(0.0, 106)
        assertEquals(0.0816, currentY(), 0.001)
        feed(-0.4, 60)
        assertEquals(0.0996, currentY(), 0.001)
        feed(-0.4, 60)
        assertEquals(0.0816, currentY(), 0.001)
        feed(0.0, 106)
        assertEquals(0.0180, currentY(), 0.001)
        feed(0.4, 60)
        assertEquals(0.0, currentY(), 0.001)
    }

    @Test
    fun repeatedRoundTripsDoNotAccumulateGravityLeakageFromGyroBias() {
        val monitor = PodMonitor()
        val dt = 0.005
        val gravity = Vec3.EZ * 9.80665
        val raw = shortArrayOf(0, -20, 15, 0, 0, 2049)
        val stationaryGyro = Vec3(0.0, Math.toRadians(-1.4), Math.toRadians(1.05))
        val movingGyro = stationaryGyro + Vec3(-0.025, 0.0, 0.0)
        var index = 0L
        fun feed(acceleration: Double, count: Int, gyro: Vec3 = movingGyro) {
            repeat(count) {
                monitor.push(ImuSample(index++, gyro, gravity + Vec3(0.0, acceleration, 0.0), false), raw, 0, dt)
            }
        }
        fun currentY(): Double = requireNotNull(monitor.snapshot(index * 5).trail).planePoints.last().position.y

        feed(0.0, 120, stationaryGyro)
        val initial = requireNotNull(requireNotNull(monitor.setPlotOriginHere()).trail)
        assertEquals(0.0, initial.planePoints.last().position.y, 0.0)
        repeat(5) {
            feed(1.0, 40)
            feed(0.0, 60)
            feed(-1.0, 80)
            feed(0.0, 60)
            feed(1.0, 40)
            feed(0.0, 500, stationaryGyro)
            assertEquals("round trip ${it + 1}", 0.0, currentY(), 0.010)
        }

        // With the same zero point, sustained motion in one direction should accumulate displacement.
        repeat(3) {
            feed(1.0, 40)
            feed(0.0, 60)
            feed(-1.0, 40)
            feed(0.0, 500, stationaryGyro)
            assertEquals("one-way slide ${it + 1}", 0.1 * (it + 1), currentY(), 0.020)
        }
    }

    @Test
    fun settingPlotOriginDuringAConstantVelocitySlideOnlyTranslatesTheCharts() {
        val monitor = PodMonitor()
        val reference = PodMonitor()
        val dt = 0.01
        val gravity = Vec3.EZ * 9.80665
        val raw = ShortArray(6)
        var index = 0L
        fun push(acceleration: Double, count: Int) {
            repeat(count) {
                val sample = ImuSample(index++, Vec3.ZERO, gravity + Vec3(0.0, acceleration, 0.0), saturated = false)
                monitor.push(sample, raw, 0, dt, index * 10)
                reference.push(sample, raw, 0, dt, index * 10)
            }
        }

        assertEquals(null, monitor.setPlotOriginHere())
        push(0.0, 50)
        push(1.0, 20)
        push(0.0, 10)
        val before = monitor.snapshot(index * 10)
        val originalTrail = requireNotNull(before.trail)
        val origin = originalTrail.points.last().position
        assertTrue(origin.y > 0.0)

        val centered = requireNotNull(monitor.setPlotOriginHere())
        val centeredTrail = requireNotNull(centered.trail)
        assertEquals(originalTrail.receivedAtMs, centeredTrail.receivedAtMs)
        assertEquals(originalTrail.points.map { it.copy(position = it.position - origin) }, centeredTrail.points)
        assertEquals(originalTrail.planePoints.map { it.copy(position = it.position - origin) }, centeredTrail.planePoints)
        assertEquals(Vec3.ZERO, centeredTrail.planePoints.last().position)
        assertEquals(before.rawRows, centered.rawRows)
        assertTrue(centered.peakYMetres >= before.peakYMetres)

        push(0.0, 20)
        val coasting = requireNotNull(monitor.snapshot(index * 10).trail).planePoints.last().position
        assertTrue(coasting.y > 0.0)
        push(-1.0, 20)
        push(0.0, 90)
        val correctedTrail = requireNotNull(reference.snapshot(index * 10).trail).planePoints
        val correctedOrigin = correctedTrail.single { abs(it.ageSeconds - 1.30f) < 0.001f }.position
        val stopped = correctedTrail.last().position
        val relative = requireNotNull(monitor.snapshot(index * 10).trail).planePoints.last().position
        assertEquals(0.10, stopped.y, 1e-9)
        assertEquals(stopped - correctedOrigin, relative)

        monitor.interruptTrajectory()
        assertEquals(null, monitor.setPlotOriginHere())
        push(0.0, 50)
        assertEquals(relative, requireNotNull(monitor.snapshot(index * 10).trail).planePoints.last().position)
    }

    @Test
    fun briefSensorSpikeKeepsTheRestingPositionUntilMotionPersists() {
        val monitor = PodMonitor()
        val raw = ShortArray(6)
        var index = 0L
        fun push(acceleration: Double, count: Int) {
            repeat(count) {
                val sample = ImuSample(index++, Vec3.ZERO, Vec3(0.0, acceleration, 9.80665), false)
                monitor.push(sample, raw, 0, 0.005)
            }
        }
        fun position() = requireNotNull(monitor.snapshot(index * 5).trail).planePoints.last().position

        push(0.0, 100)
        val resting = position()
        push(1.0, 4)
        assertEquals(resting, position())
        push(0.0, 200)
        assertEquals(resting, position())
        push(1.0, 40)
        assertTrue(position().y > 0.015)
    }

    @Test
    fun plotOriginKeepsTheSameDisplayedSampleDuringEndpointCorrection() {
        val monitor = PodMonitor()
        val reference = PodMonitor()
        val raw = ShortArray(6)
        var index = 0L
        fun push(acceleration: Double, count: Int) {
            repeat(count) {
                val sample = ImuSample(index++, Vec3.ZERO, Vec3(0.0, acceleration, 9.80665), false)
                monitor.push(sample, raw, 0, 0.01)
                reference.push(sample, raw, 0, 0.01)
            }
        }
        fun points(monitor: PodMonitor) = requireNotNull(monitor.snapshot(index * 10).trail).planePoints

        push(0.0, 40)
        push(1.0, 20)
        val liveOrigin = points(reference).last().position
        requireNotNull(monitor.setPlotOriginHere())
        push(-0.8, 20)
        push(0.0, 35)

        val finalTrace = points(reference)
        val zeroAge = 0.55f
        val correctedOrigin = finalTrace.single { abs(it.ageSeconds - zeroAge) < 0.001f }.position
        assertEquals(liveOrigin, correctedOrigin)
        val centeredTrace = points(monitor)
        assertEquals(Vec3.ZERO, centeredTrace.single { abs(it.ageSeconds - zeroAge) < 0.001f }.position)
        assertEquals(finalTrace.last().position - correctedOrigin, centeredTrace.last().position)
        assertTrue(centeredTrace.last().position.y > 0.005)
    }

    @Test
    fun longOneWayMovementKeepsItsDisplacementThroughFallbackAndRest() {
        val monitor = PodMonitor()
        val raw = ShortArray(6)
        var index = 0L
        fun push(acceleration: Double, count: Int) {
            repeat(count) {
                val sample = ImuSample(index++, Vec3.ZERO, Vec3(0.0, acceleration, 9.80665), false)
                monitor.push(sample, raw, 0, 0.005)
            }
        }
        fun position() = requireNotNull(monitor.snapshot(index * 5).trail).planePoints.last().position.y

        push(0.0, 100)
        push(0.9, 50)
        val beforeFallback = position()
        assertEquals(0.028125, beforeFallback, 0.001)
        repeat(7) {
            push(0.35, 100)
            push(-0.35, 100)
        }
        assertTrue(position() > beforeFallback)
        push(-0.9, 50)
        val atStop = position()
        assertTrue("display immediately after braking: $atStop m", atStop > 0.08)
        push(0.0, 200)
        val settled = position()
        assertTrue("display after rest confirmation: $settled m", settled > 0.08)
        assertEquals(atStop, settled, 0.02)
        push(0.0, 400)
        assertEquals(settled, position(), 1e-9)
    }

    @Test
    fun tenCentimetreRoundTripHoldsBothStopsWithAlternatingGyroNoise() {
        val monitor = PodMonitor()
        val raw = ShortArray(6)
        var index = 0L
        fun feed(acceleration: Double, count: Int, noisyRest: Boolean = false) {
            repeat(count) { i ->
                val noise = if (noisyRest) 0.063 * if (i % 2 == 0) 1.0 else -1.0 else 0.0
                val sample = ImuSample(index++, Vec3(noise, noise, 0.0), Vec3(0.0, acceleration, 9.80665), false)
                monitor.push(sample, raw, 0, 0.005)
            }
        }
        fun y() = requireNotNull(monitor.snapshot(index * 5).trail).planePoints.last().position.y
        fun slide(direction: Double) {
            feed(direction, 40)
            feed(0.0, 60)
            feed(-direction, 40)
        }

        feed(0.0, 100)
        slide(1.0)
        feed(0.0, 200, noisyRest = true)
        assertEquals(0.10, y(), 0.01)
        val outboundStop = y()
        feed(0.0, 400, noisyRest = true)
        assertEquals(outboundStop, y(), 1e-9)
        slide(-1.0)
        feed(0.0, 200, noisyRest = true)
        assertEquals(0.0, y(), 0.01)
        val returnStop = y()
        feed(0.0, 400, noisyRest = true)
        assertEquals(returnStop, y(), 1e-9)
    }

    @Test
    fun noisyStartupTracksAStraightSlideAndKeepsManualOriginAtItsStop() {
        val monitor = PodMonitor()
        val raw = ShortArray(6)
        var index = 0L
        fun feed(acceleration: Double, count: Int) {
            repeat(count) {
                val variance = if (index % 2 == 0L) 0.063 else -0.063
                val sample = ImuSample(index++, Vec3(variance, variance, 0.0), Vec3(0.0, acceleration, 9.80665), false)
                monitor.push(sample, raw, 0, 0.005)
            }
        }
        fun y() = requireNotNull(monitor.snapshot(index * 5).trail).planePoints.last().position.y
        fun slide(direction: Double) {
            feed(direction, 40)
            feed(0.0, 60)
            feed(-direction, 40)
            feed(0.0, 300)
        }

        feed(0.0, 200)
        slide(1.0)
        assertEquals(0.10, y(), 0.01)
        requireNotNull(monitor.setPlotOriginHere())
        feed(0.0, 200)
        assertEquals(0.0, y(), 1e-9)
        slide(-1.0)
        assertEquals(-0.10, y(), 0.01)
    }

    @Test
    fun continuousCircleWithVerticalBiasStaysRoundAndDoesNotClimb() {
        val monitor = PodMonitor()
        val raw = ShortArray(6)
        val gravity = Vec3(0.0, 0.0, 9.80665)
        val dt = 0.005
        val samplesPerTurn = 500
        val omega = 2 * Math.PI / (samplesPerTurn * dt)
        val magnitude = 0.08 * omega * omega
        var index = 0L
        fun push(linear: Vec3) {
            monitor.push(ImuSample(index++, Vec3.ZERO, gravity + linear, saturated = false), raw, 0, dt)
        }

        repeat(100) { push(Vec3.ZERO) }
        repeat(8 * samplesPerTurn) { i ->
            val angle = omega * (i + 1) * dt
            push(Vec3(0.0, -magnitude * cos(angle), 0.26 - magnitude * sin(angle)))
        }

        val trail = requireNotNull(monitor.snapshot(20_500).trail)
        assertTrue(trail.points.first().ageSeconds <= 2f)
        assertTrue(trail.planePoints.first().ageSeconds > 5.9f)
        val lastTurn = trail.planePoints.takeLastWhile { it.ageSeconds <= samplesPerTurn * dt }
        val width = lastTurn.maxOf { it.position.y } - lastTurn.minOf { it.position.y }
        val height = lastTurn.maxOf { it.position.z } - lastTurn.minOf { it.position.z }
        assertTrue(width in 0.08..0.12)
        assertEquals(width, height, 0.008)
        assertTrue((lastTurn.last().position - lastTurn.first().position).norm() < 0.015)
    }

    @Test
    fun shortFourCentimetreLiftWithImpactDoesNotExpandToTensOfCentimetres() {
        val monitor = PodMonitor()
        val raw = ShortArray(6)
        val gravity = Vec3(0.0, 0.0, 9.80665)
        val dt = 0.005
        var index = 0L
        fun push(accZ: Double, count: Int) {
            repeat(count) {
                monitor.push(ImuSample(index++, Vec3.ZERO, gravity + Vec3(0.0, 0.0, accZ), saturated = false), raw, 0, dt)
            }
        }

        push(0.0, 90)
        val halfMove = 32
        val acceleration = 0.04 / ((halfMove * dt) * (halfMove * dt))
        push(acceleration, halfMove)
        push(-acceleration, halfMove)
        push(12.0, 2)
        push(0.0, 90)
        val provisional = requireNotNull(monitor.snapshot(1_250).trail)
        assertTrue(provisional.planePoints.maxOf { abs(it.position.z) } < 0.075)
        push(0.0, 100)
        val stopped = requireNotNull(monitor.snapshot(1_750).trail)
        assertTrue(stopped.planePoints.maxOf { abs(it.position.z) } < 0.075)
        assertTrue(stopped.points.last().position.z in 0.015..0.065)
    }

    @Test
    fun movingPodDoesNotReplaceCalibration() {
        val monitor = PodMonitor()
        val raw = ShortArray(6)
        monitor.awaitHardwareZero()
        monitor.hardwareZeroResult(applied = true, receivedAtMs = 0)
        repeat(150) {
            val acceleration = Vec3(if (it % 2 == 0) 1.0 else -1.0, 0.0, 9.80665)
            monitor.push(ImuSample(it.toLong(), Vec3.ZERO, acceleration, saturated = false), raw, 0, 0.01)
        }
        assertEquals(PodZeroStatus.Collecting, monitor.zeroStatus)
        monitor.timeOutZeroCalibration()
        assertEquals(PodZeroStatus.TryAgain, monitor.zeroStatus)
        assertEquals(null, monitor.snapshot(1_500).trail)
    }

    @Test
    fun automaticReferenceAndAxisScaleSurviveExpiryOfBothTrailWindows() {
        val monitor = PodMonitor()
        val raw = ShortArray(6)
        val gravity = Vec3.EZ * 9.80665
        val dt = 0.01
        val steps = 32
        var index = 0L
        fun feed(count: Int, linear: Vec3 = Vec3.ZERO) {
            repeat(count) { monitor.push(ImuSample(index++, Vec3.ZERO, gravity + linear, false), raw, 0, dt) }
        }

        fun slide(displacement: Vec3) {
            val acceleration = displacement * (1.0 / ((steps * dt) * (steps * dt)))
            feed(steps, acceleration)
            feed(steps, acceleration * -1.0)
            feed(80)
        }

        feed(50)
        slide(Vec3(0.0, 0.08, 0.10))
        val first = monitor.snapshot(1_940)
        assertEquals(PodZeroStatus.Idle, monitor.zeroStatus)
        val firstPoint = requireNotNull(first.trail).points.last().position
        assertEquals(0.08, firstPoint.y, 1e-9)
        assertEquals(0.10, firstPoint.z, 1e-9)
        assertEquals(10, motionAxisLimitCm(maxOf(first.peakYMetres, first.peakZMetres)))

        feed(700)
        val expired = requireNotNull(monitor.snapshot(8_940).trail)
        assertTrue(expired.points.all { it.position == firstPoint })
        assertTrue(expired.planePoints.all { it.position == firstPoint })

        slide(Vec3(0.0, 0.07, 0.0))
        val expanded = monitor.snapshot(10_380)
        assertEquals(20, motionAxisLimitCm(expanded.peakYMetres))
        assertEquals(0.15, requireNotNull(expanded.trail).planePoints.last().position.y, 1e-9)

        slide(Vec3(0.0, -0.15, -0.10))
        feed(700)
        val returned = monitor.snapshot(18_820)
        assertTrue(requireNotNull(returned.trail).planePoints.all { it.position.norm() < 1e-9 })
        assertEquals(20, motionAxisLimitCm(returned.peakYMetres))
    }

    @Test
    fun verticalReversalIsVisibleBeforeRestWithImmutableHistoryInBothTrackingModes() {
        for (noisy in listOf(false, true)) {
            val monitor = PodMonitor()
            val raw = ShortArray(6)
            val dt = 0.005
            var index = 0L
            fun feed(acceleration: Double, count: Int) {
                repeat(count) {
                    val vibration = if (!noisy) 0.0 else if (index % 2 == 0L) 0.063 else -0.063
                    val sample = ImuSample(index++, Vec3(vibration, vibration, 0.0), Vec3(0.0, 0.0, 9.80665 + acceleration), false)
                    monitor.push(sample, raw, 0, dt)
                }
            }
            fun points() = requireNotNull(monitor.snapshot(index * 5).trail).planePoints
            fun z() = points().last().position.z

            feed(0.0, 200)
            feed(-0.3, 80)
            feed(0.0, 50)
            feed(0.3, 80)
            val turnaround = z()
            assertEquals(-0.078, turnaround, 0.012)
            val upward = MutableList(8) {
                feed(0.3, 10)
                z()
            }
            assertTrue("reversal should be visible without waiting for rest, noisy=$noisy", upward.last() > turnaround + 0.015)
            assertTrue(upward.zipWithNext().all { (a, b) -> b >= a - 0.001 })
            feed(0.0, 50)
            feed(-0.3, 80)
            val beforeRest = points()
            val rest = MutableList(30) {
                feed(0.0, 10)
                z()
            }
            assertTrue("endpoint correction must remain continuous, noisy=$noisy path=${listOf(beforeRest.last().position.z) + rest}",
                (listOf(beforeRest.last().position.z) + rest).zipWithNext().all { (a, b) -> abs(a - b) <= 0.011 })
            assertEquals(0.0, rest.last(), 0.012)
            val afterwards = points()
            val matched = beforeRest.mapNotNull { previous ->
                afterwards.firstOrNull { abs(it.ageSeconds - previous.ageSeconds - 1.5f) < 0.001f }
                    ?.let { previous.position to it.position }
            }
            assertTrue(matched.size > 10)
            assertTrue("published trajectory was rewritten, noisy=$noisy", matched.all { (before, after) -> before == after })
        }
    }

    @Test
    fun multisecondHeartRecoversItsWidthAndReturnsToItsStartingPosition() {
        val monitor = PodMonitor()
        val raw = ShortArray(6)
        val gravity = Vec3.EZ * 9.80665
        val dt = 0.005
        val count = 800
        var index = 0L
        fun push(linear: Vec3) = monitor.push(ImuSample(index++, Vec3.ZERO, gravity + linear, false), raw, 0, dt)
        fun heart(i: Int): Vec3 {
            val u = (i.toDouble() / count).coerceIn(0.0, 1.0)
            val angle = 2 * Math.PI * u * u * u * (10 + u * (-15 + 6 * u))
            val s = sin(angle)
            return Vec3(
                0.12 * s * s * s,
                0.0,
                0.0075 * (13 * cos(angle) - 5 * cos(2 * angle) - 2 * cos(3 * angle) - cos(4 * angle) - 5),
            )
        }
        repeat(100) { push(Vec3.ZERO) }
        for (i in 0..count) {
            push((heart(i + 1) - heart(i) * 2.0 + heart(i - 1)) * (1.0 / (dt * dt)))
        }
        repeat(180) { push(Vec3.ZERO) }

        val frames = requireNotNull(monitor.snapshot(5_405).trail).planePoints
        val points = frames.map { it.position }
        assertEquals(0.24, points.maxOf { it.x } - points.minOf { it.x }, 0.02)
        assertEquals(0.217, points.maxOf { it.z } - points.minOf { it.z }, 0.02)
        assertEquals("closed path endpoint", 0.0, (points.last() - points.first()).norm(), 0.01)
        val pathError = frames.filter { it.ageSeconds in 0.9f..4.9f }.map { frame ->
            val reference = heart(count + 180 - (frame.ageSeconds / dt).roundToInt())
            (frame.position - reference).norm()
        }
        assertTrue("mean position error: ${pathError.average()} m", pathError.average() < 0.01)
    }

    @Test
    fun axisStartsAtTenCentimetresAndRoundsUpByTen() {
        assertEquals(10, motionAxisLimitCm(0.0))
        assertEquals(10, motionAxisLimitCm(0.10))
        assertEquals(20, motionAxisLimitCm(0.101))
        assertEquals(20, motionAxisLimitCm(0.20))
        assertEquals(30, motionAxisLimitCm(0.235))
    }
}
