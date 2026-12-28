package com.openrunpod.ml

import com.openrunpod.algo.AccelCalibrator
import com.openrunpod.algo.Vec3
import kotlin.math.abs

/** Gyroscope offset from a stable window, in rad/s. */
internal class RestingGyroBias(private val duration: Double = 1.0) {
    private var count = 0
    var seconds = 0.0
        private set
    private var accSum = Vec3.ZERO
    private var gyroSum = Vec3.ZERO
    private var accSquares = 0.0
    private var gyroSquares = 0.0

    fun push(acc: Vec3, gyro: Vec3, dt: Double): Vec3? {
        if (abs(acc.norm() - AccelCalibrator.G) > 0.8 || gyro.norm() > 0.25) {
            reset()
            return null
        }
        if (count > 0 && ((acc - accSum * (1.0 / count)).norm() > 0.40 ||
                (gyro - gyroSum * (1.0 / count)).norm() > 0.14)
        ) {
            reset()
            return null
        }
        count++
        seconds += dt
        accSum += acc
        gyroSum += gyro
        accSquares += acc.dot(acc)
        gyroSquares += gyro.dot(gyro)
        val accMean = accSum * (1.0 / count)
        val gyroMean = gyroSum * (1.0 / count)
        val stable = accSquares / count - accMean.dot(accMean) < 0.15 * 0.15 &&
            gyroSquares / count - gyroMean.dot(gyroMean) < 0.05 * 0.05
        if (stable && seconds + 1e-9 < duration) return null
        reset()
        return gyroMean.takeIf { stable }
    }

    fun reset() {
        count = 0
        seconds = 0.0
        accSum = Vec3.ZERO
        gyroSum = Vec3.ZERO
        accSquares = 0.0
        gyroSquares = 0.0
    }
}

/** Explicit rest capture averages short vibrations while still rejecting definite foot motion. */
internal class RestLearningMonitor(duration: Double) {
    private val stable = RestingGyroBias(duration)
    private var blockSeconds = 0.0
    private var acceleration = Vec3.ZERO
    private var angularRate = Vec3.ZERO
    val seconds get() = stable.seconds + blockSeconds

    fun push(acc: Vec3, gyro: Vec3, dt: Double): Vec3? {
        if (abs(acc.norm() - AccelCalibrator.G) > 1.6 || gyro.norm() > 0.25) {
            reset()
            return null
        }
        acceleration += acc * dt
        angularRate += gyro * dt
        blockSeconds += dt
        if (blockSeconds + 1e-9 < 0.10) return null
        val result = stable.push(acceleration * (1 / blockSeconds), angularRate * (1 / blockSeconds), blockSeconds)
        blockSeconds = 0.0
        acceleration = Vec3.ZERO
        angularRate = Vec3.ZERO
        return result
    }

    fun reset() {
        stable.reset()
        blockSeconds = 0.0
        acceleration = Vec3.ZERO
        angularRate = Vec3.ZERO
    }
}
