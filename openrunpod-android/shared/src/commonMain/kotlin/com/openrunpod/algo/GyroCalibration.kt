package com.openrunpod.algo

import com.openrunpod.ui.localized

import com.openrunpod.platform.formatUs
import com.openrunpod.platform.toDegrees
import com.openrunpod.ml.Ridge
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/** Maps angular rates to the accelerometer body frame. */
data class GyroCalibration(val bias: Vec3, val x: Vec3, val y: Vec3, val z: Vec3) {
    fun apply(raw: Vec3): Vec3 = correctRate(raw - bias)
    internal fun correctRate(rate: Vec3): Vec3 = Vec3(x.dot(rate), y.dot(rate), z.dot(rate))
}

internal data class RotationFrame(val gyro: Vec3, val seconds: Double)
internal data class CalibrationRotation(val before: Vec3, val after: Vec3, val frames: List<RotationFrame>)
internal data class GyroCalibrationInput(val bias: Vec3, val rotations: List<CalibrationRotation>)

internal class GyroRotationCollector(initialTarget: Int = MIN_ROTATIONS) {
    private val rotations = mutableListOf<CalibrationRotation>()
    private var before: Vec3? = null
    private val frames = mutableListOf<RotationFrame>()
    private var quietTime = 0.0
    private var quietAcc = Vec3.ZERO
    private var quietGyro = Vec3.ZERO
    private var quietCount = 0
    private var staticGyro = Vec3.ZERO
    private var staticCount = 0
    private var moving = false
    private var rotationTooLong = false

    private var acc = Vec3.ZERO
    private var gyro = Vec3.ZERO
    private var accSquare = 0.0
    private var gyroSquare = 0.0
    private var count = 0
    private var elapsed = 0.0
    var target = initialTarget
        private set

    val size get() = rotations.size
    val targetReached get() = size >= target
    val stationary get() = quietTime >= 1.0
    val restingUp get() = before
    val settleTenthsRemaining get() = ceil((1.0 - quietTime) * 10.0).toInt().coerceAtLeast(0)

    fun push(sample: ImuSample, dt: Double) {
        if (targetReached) return
        if (sample.saturated) {
            interrupt()
            return
        }
        acc += sample.acc
        gyro += sample.gyro
        accSquare += sample.acc.dot(sample.acc)
        gyroSquare += sample.gyro.dot(sample.gyro)
        count++
        elapsed += dt
        if (elapsed < 0.025) return
        val meanAcc = acc * (1.0 / count)
        val meanGyro = gyro * (1.0 / count)
        val nearZero = if (staticCount == 0) meanGyro.norm() < 0.25 else (meanGyro - bias()).norm() < 0.06
        val quiet = nearZero &&
            abs(meanAcc.norm() - AccelCalibrator.G) < 0.7 &&
            accSquare / count - meanAcc.dot(meanAcc) < 0.22 * 0.22 &&
            gyroSquare / count - meanGyro.dot(meanGyro) < 0.06 * 0.06 &&
            (quietCount == 0 || (meanAcc - quietAcc * (1.0 / quietCount)).norm() < 0.25)

        if (!quiet) {
            moving = before != null
            clearQuiet()
        } else if (!stationary) {
            quietTime += elapsed
            quietAcc += meanAcc
            quietGyro += meanGyro
            quietCount++
        }

        if (moving && !rotationTooLong) {
            if (frames.size >= 600) {
                frames.clear()
                rotationTooLong = true
            } else {
                frames += RotationFrame(meanGyro, elapsed)
            }
        }
        if (stationary && quietCount > 0) {
            val gravity = quietAcc.normalized()
            val start = before
            if (moving && start != null && !rotationTooLong && start.dot(gravity) < 0.94) {
                rotations += CalibrationRotation(start, gravity, frames.toList())
            }
            staticGyro += quietGyro
            staticCount += quietCount
            quietCount = 0
            before = gravity
            moving = false
            rotationTooLong = false
            frames.clear()
        }
        clearBlock()
    }

    fun snapshot(): GyroCalibrationInput = GyroCalibrationInput(bias(), rotations.toList())

    fun collectMore() {
        check(targetReached && target < MAX_ROTATIONS)
        target = (size + EXTRA_ROTATIONS).coerceAtMost(MAX_ROTATIONS)
        interrupt()
    }

    fun interrupt() {
        before = null
        frames.clear()
        moving = false
        rotationTooLong = false
        clearQuiet()
        clearBlock()
    }

    private fun bias() = staticGyro * (1.0 / staticCount)

    private fun clearQuiet() {
        quietTime = 0.0
        quietAcc = Vec3.ZERO
        quietGyro = Vec3.ZERO
        quietCount = 0
    }

    private fun clearBlock() {
        acc = Vec3.ZERO
        gyro = Vec3.ZERO
        accSquare = 0.0
        gyroSquare = 0.0
        count = 0
        elapsed = 0.0
    }

    companion object {
        const val MIN_ROTATIONS = 16
        const val EXTRA_ROTATIONS = 4
        const val MAX_ROTATIONS = 48
    }
}

/**
 * Mikov et al. (ICINS 2020): integrate each rotation and compare its predicted endpoint gravity
 * to the resting accelerometer. The combined transform captures scale, coupling and alignment.
 * Gravity vectors supply the tilt constraint without Euler singularities.
 */
internal object GyroCalibrator {
    data class Result(val calibration: GyroCalibration?, val message: String)

    fun fit(input: GyroCalibrationInput): Result {
        val rotations = input.rotations
        if (rotations.size < GyroRotationCollector.MIN_ROTATIONS) {
            return Result(null, localized("방향을 바꾼 회전을 16개 이상 모으세요.", "Collect at least 16 rotations in different directions."))
        }
        val train = rotations.filterIndexed { index, _ -> index % 4 != 3 }
        val validation = rotations.filterIndexed { index, _ -> index % 4 == 3 }
        val identity = cal(input.bias, DoubleArray(9))
        val candidate = solve(input.bias, train)
            ?: return Result(null, localized("회전 방향이 충분히 다양하지 않습니다. 여러 축으로 비스듬하게도 돌려 보세요.", "Try rotating diagonally around several axes for more variety."))
        val before = rms(identity, validation)
        val after = rms(candidate, validation)
        val report = formatUs(localized("검증 회전의 중력 방향 오차 %.2f° → %.2f°", "Gravity direction error on validation rotations %.2f° → %.2f°"), before, after)
        if (after > 2.0 || after > before + 0.05) {
            return Result(null, localized("$report. 검증 오차가 2° 이내이고 보정 후 오차가 커지지 않아야 저장할 수 있습니다.", "$report. To save, the error must be within 2° and no higher than before calibration."))
        }
        return Result(
            solve(input.bias, rotations) ?: candidate,
            report,
        )
    }

    private fun cal(bias: Vec3, p: DoubleArray) = GyroCalibration(
        bias, Vec3(1 + p[0], p[1], p[2]), Vec3(p[3], 1 + p[4], p[5]), Vec3(p[6], p[7], 1 + p[8]),
    )

    private fun residual(c: GyroCalibration, rotations: List<CalibrationRotation>): DoubleArray {
        val result = DoubleArray(rotations.size * 3)
        rotations.forEachIndexed { i, rotation ->
            var q = Quat.IDENTITY
            for (frame in rotation.frames) q = q.integrate(c.apply(frame.gyro), frame.seconds)
            val r = q.conjugate().rotate(rotation.before) - rotation.after
            result[i * 3] = r.x
            result[i * 3 + 1] = r.y
            result[i * 3 + 2] = r.z
        }
        return result
    }

    private fun rms(c: GyroCalibration, rotations: List<CalibrationRotation>): Double {
        val r = residual(c, rotations)
        return toDegrees(sqrt(r.sumOf { it * it } / rotations.size))
    }

    private fun solve(bias: Vec3, rotations: List<CalibrationRotation>): GyroCalibration? {
        var p = DoubleArray(9)
        repeat(10) { iteration ->
            val r = residual(cal(bias, p), rotations)
            val jac = Array(9) { i ->
                val shifted = p.copyOf().also { it[i] += 0.0001 }
                residual(cal(bias, shifted), rotations).also { row ->
                    for (j in row.indices) row[j] = (row[j] - r[j]) / 0.0001
                }
            }
            fun dot(a: DoubleArray, b: DoubleArray) = a.indices.sumOf { a[it] * b[it] }
            val h = Array(9) { i -> DoubleArray(9) { j -> dot(jac[i], jac[j]) } }
            if (iteration == 0 && !observable(h)) return null
            val rhs = DoubleArray(9) { i -> -dot(jac[i], r) - 0.002 * p[i] }
            for (i in p.indices) h[i][i] += 0.002
            val step = Ridge.solve(h, rhs)
            p = DoubleArray(9) { i -> p[i] + step[i] }
            if (p.any { it !in -0.2..0.2 }) return null
            if (step.all { abs(it) < 1e-6 }) return cal(bias, p)
        }
        return cal(bias, p)
    }

    private fun observable(h: Array<DoubleArray>): Boolean {
        val a = Array(h.size) { h[it].copyOf() }
        val threshold = a.indices.maxOf { a[it][it] } * 1e-4
        for (k in a.indices) {
            val pivot = (k until a.size).maxBy { abs(a[it][k]) }
            if (abs(a[pivot][k]) <= threshold) return false
            val row = a[pivot]
            a[pivot] = a[k]
            a[k] = row
            for (i in k + 1 until a.size) {
                val ratio = a[i][k] / row[k]
                for (j in k + 1 until a.size) a[i][j] -= ratio * row[j]
            }
        }
        return true
    }
}
