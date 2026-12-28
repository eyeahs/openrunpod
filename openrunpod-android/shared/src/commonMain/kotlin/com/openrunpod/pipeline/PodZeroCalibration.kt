package com.openrunpod.pipeline

import com.openrunpod.algo.AccelCalibrator
import com.openrunpod.algo.ImuSample
import com.openrunpod.algo.Vec3
import kotlin.math.abs

internal const val POD_REST_ACCEL_TOLERANCE = 0.17

internal enum class PodZeroStatus {
    Idle, ApplyingHardware, Collecting, Applied, TryAgain, HardwareFailed, Disconnected;

    val busy: Boolean get() = this == ApplyingHardware || this == Collecting
}

internal class PodRestWindow {
    var seconds = 0.0
        private set
    private var count = 0
    private var sumAcc = Vec3.ZERO
    private var sumGyro = Vec3.ZERO
    val acc: Vec3 get() = sumAcc * (1.0 / count)
    val gyro: Vec3 get() = sumGyro * (1.0 / count)

    fun add(sample: ImuSample, dt: Double) {
        if (abs(sample.acc.norm() - AccelCalibrator.G) > 1.0 || sample.gyro.norm() > 0.25) {
            clear()
            return
        }
        if (count > 0 && ((sample.acc - acc).norm() > POD_REST_ACCEL_TOLERANCE || (sample.gyro - gyro).norm() > 0.06)) clear()
        sumAcc += sample.acc
        sumGyro += sample.gyro
        count++
        seconds += dt
    }

    fun clear() {
        count = 0
        sumAcc = Vec3.ZERO
        sumGyro = Vec3.ZERO
        seconds = 0.0
    }
}

/** Collects a steady reference after the pod acknowledges the hardware offset. */
internal class PodZeroCalibration {
    data class Reference(val acc: Vec3, val gyro: Vec3)

    private val rest = PodRestWindow()
    private var startsAtMs = 0L
    var status = PodZeroStatus.Idle
        private set

    fun awaitHardware() {
        status = PodZeroStatus.ApplyingHardware
    }

    fun hardwareResult(applied: Boolean, receivedAtMs: Long) {
        if (status != PodZeroStatus.ApplyingHardware) return
        rest.clear()
        startsAtMs = receivedAtMs
        status = if (applied) PodZeroStatus.Collecting else PodZeroStatus.HardwareFailed
    }

    fun push(sample: ImuSample, dt: Double, receivedAtMs: Long): Reference? {
        if (status != PodZeroStatus.Collecting || receivedAtMs < startsAtMs) return null
        if (sample.saturated) {
            rest.clear()
            return null
        }
        rest.add(sample, dt)
        if (rest.seconds < 0.65) return null
        val reference = Reference(rest.acc, rest.gyro)
        rest.clear()
        status = PodZeroStatus.Applied
        return reference
    }

    fun timeOut() {
        status = when (status) {
            PodZeroStatus.ApplyingHardware -> PodZeroStatus.HardwareFailed
            PodZeroStatus.Collecting -> PodZeroStatus.TryAgain
            else -> return
        }
        rest.clear()
    }

    fun interrupt() = rest.clear()

    fun reset() {
        rest.clear()
        status = if (status.busy) PodZeroStatus.Disconnected else PodZeroStatus.Idle
    }
}
