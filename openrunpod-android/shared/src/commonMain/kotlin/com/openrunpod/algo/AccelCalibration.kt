package com.openrunpod.algo

import com.openrunpod.ui.localized

import com.openrunpod.platform.formatUs
import com.openrunpod.platform.toRadians
import com.openrunpod.ml.Ridge
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Per-axis accelerometer bias and scale correction: a_corr = scale ∘ (a_raw − bias)
 *
 * In simulations, even a 10 mg bias shifts grade by 0.3–0.7 percentage points depending on speed
 * and mounting angle. LSM6 sensors can have factory offsets up to ±40 mg.
 * Calibrating the sensor reduces zero drift when the pod is remounted at a different angle.
 */
data class AccelCalibration(
    val bias: Vec3,
    val scale: Vec3,
    val residualMg: Double,
    val poses: Int,
) {
    fun apply(a: Vec3) = Vec3((a.x - bias.x) * scale.x, (a.y - bias.y) * scale.y, (a.z - bias.z) * scale.z)

    companion object {
        val IDENTITY = AccelCalibration(Vec3.ZERO, Vec3(1.0, 1.0, 1.0), 0.0, 0)
    }
}

/**
 * Six-position static calibration.
 * Place the pod on a desk for a few seconds with each of ±X, ±Y and ±Z facing up in turn.
 * Detect rest, average acceleration per pose and solve |scale ∘ (a − bias)| = g with Gauss–Newton.
 */
class AccelPoseCollector(
    private val odrHz: Double = com.openrunpod.protocol.PodProtocol.NOMINAL_ODR_HZ,
    private val minStillSec: Double = 2.0,
    private val maxStillSec: Double = 4.0,
) {
    class Pose(
        val meanAcc: Vec3,
        val seconds: Double,
    ) {
        /** Upward axis with the largest component opposite gravity */
        val face: String get() {
            val a = meanAcc
            val ax = abs(a.x)
            val ay = abs(a.y)
            val az = abs(a.z)
            return when {
                ax >= ay && ax >= az -> if (a.x > 0) "+X" else "−X"
                ay >= az -> if (a.y > 0) "+Y" else "−Y"
                else -> if (a.z > 0) "+Z" else "−Z"
            }
        }

        /** Exclude tilted validation poses from the six-position progress count. */
        val alignedFace: String?
            get() {
                val dominant = maxOf(abs(meanAcc.x), abs(meanAcc.y), abs(meanAcc.z))
                return face.takeIf { dominant > 0.906 * meanAcc.norm() }
            }

        val verifiesCalibration: Boolean get() = AccelVerificationPose.matches(meanAcc)
    }

    private val win = (odrHz * 0.25).toInt().coerceAtLeast(20) // Detect rest over a 0.25-second window.
    private val accBuf = ArrayDeque<Vec3>()
    private val gyroBuf = ArrayDeque<Vec3>()
    private var segSum = Vec3.ZERO
    private var segN = 0
    private var committed = false

    val poses = ArrayList<Pose>()
    var still = false
        private set
    val restingFace: String?
        get() = if (still) Pose(segSum, 0.0).alignedFace else null
    val restingUp: Vec3?
        get() = if (still) segSum.normalized().takeIf { it != Vec3.ZERO } else null
    val holdTenthsRemaining: Int
        get() = ceil((maxStillSec - segN / odrHz) * 10.0 - 1e-6).toInt().coerceAtLeast(0)

    fun reset() {
        interrupt()
        poses.clear()
    }

    fun interrupt() {
        accBuf.clear()
        gyroBuf.clear()
        segSum = Vec3.ZERO
        segN = 0
        committed = false
        still = false
    }

    fun push(
        acc: Vec3,
        gyro: Vec3,
    ) {
        accBuf.addLast(acc)
        gyroBuf.addLast(gyro)
        if (accBuf.size > win) {
            accBuf.removeFirst()
            gyroBuf.removeFirst()
        }
        if (accBuf.size < win) return

        val quietAcc = quietAcceleration()
        // A very slow tilt can pass the short-window variance check while the
        // direction has already changed since the start of the hold.
        still = quietAcc != null && (segN == 0 || (quietAcc - segSum * (1.0 / segN)).norm() < 0.25)
        if (still) {
            // Accumulate the oldest sample only when the entire window is stationary.
            // This excludes pickup motion at the end of the window from the average.
            segSum += accBuf.first()
            segN++
            if (!committed && segN >= maxStillSec * odrHz) commit()
        } else {
            if (!committed && segN >= minStillSec * odrHz) commit()
            segSum = Vec3.ZERO
            segN = 0
            committed = false
        }
    }

    private fun quietAcceleration(): Vec3? {
        val m = accBuf.fold(Vec3.ZERO) { s, v -> s + v } * (1.0 / accBuf.size)
        val varA = accBuf.sumOf { (it - m).dot(it - m) } / accBuf.size
        val gm = gyroBuf.fold(Vec3.ZERO) { s, v -> s + v } * (1.0 / gyroBuf.size)
        val varG = gyroBuf.sumOf { (it - gm).dot(it - gm) } / gyroBuf.size
        // Require acceleration variation below about 10 mg RMS (3–4 mg combined sensor noise) and gyro variation below 1.7 °/s RMS.
        // Gyro bias can reach ±10 °/s, making the mean unreliable for detecting rest.
        return m.takeIf { varA < 0.10 * 0.10 && varG < 0.03 * 0.03 }
    }

    /** Replace a previous reading if the new pose is within 25° of it. */
    private fun commit() {
        committed = true
        val p = Pose(segSum * (1.0 / segN), segN / odrHz)
        val dir = p.meanAcc.normalized()
        val face = p.alignedFace
        val verification = p.verifiesCalibration
        val i = poses.indexOfFirst {
            it.alignedFace == face && it.verifiesCalibration == verification && it.meanAcc.normalized().dot(dir) > 0.906
        }
        if (i >= 0) poses[i] = p else poses += p
    }

    val faces: Set<String> get() = poses.mapNotNull(Pose::alignedFace).toSet()

    companion object {
        val ALL_FACES = listOf("+X", "−X", "+Y", "−Y", "+Z", "−Z")
    }
}

internal object AccelVerificationPose {
    const val TARGET_DEGREES = 45
    val up = Vec3(1.0, 0.0, 1.0).normalized()
    private val minDot = cos(toRadians(12.0))

    fun matches(measuredUp: Vec3): Boolean = measuredUp.normalized().dot(up) >= minDot
}

object AccelCalibrator {
    const val G = 9.80665

    /** Return (null, reason) on failure. */
    fun fit(poses: List<Vec3>): Pair<AccelCalibration?, String> {
        if (poses.size < 6) return null to localized("자세가 ${poses.size}개뿐입니다 (6면 모두 필요)", "Only ${poses.size} poses recorded. Capture all six faces.")
        // Each axis needs enough positive and negative tilt to distinguish bias from scale.
        for ((name, sel) in listOf<Pair<String, (Vec3) -> Double>>("X" to { it.x }, "Y" to { it.y }, "Z" to { it.z })) {
            if (poses.none { sel(it) > 0.6 * G } || poses.none { sel(it) < -0.6 * G }) {
                return null to localized("$name 축의 위/아래 자세가 모두 필요합니다", "Record both orientations of the $name axis.")
            }
        }
        var b = doubleArrayOf(0.0, 0.0, 0.0)
        var s = doubleArrayOf(1.0, 1.0, 1.0)
        repeat(30) {
            val jtj = Array(6) { DoubleArray(6) }
            val jtr = DoubleArray(6)
            for (p in poses) {
                val a = doubleArrayOf(p.x, p.y, p.z)
                val u = DoubleArray(3) { s[it] * (a[it] - b[it]) }
                val n = sqrt(u[0] * u[0] + u[1] * u[1] + u[2] * u[2])
                val r = n - G
                val j = DoubleArray(6)
                for (k in 0 until 3) {
                    j[k] = -u[k] * s[k] / n // ∂n/∂b_k
                    j[3 + k] = u[k] * (a[k] - b[k]) / n // ∂n/∂s_k
                }
                for (x in 0 until 6) {
                    jtr[x] += j[x] * r
                    for (y in 0 until 6) jtj[x][y] += j[x] * j[y]
                }
            }
            for (x in 0 until 6) jtj[x][x] += 1e-9
            val step = Ridge.solve(jtj, jtr)
            b = DoubleArray(3) { b[it] - step[it] }
            s = DoubleArray(3) { s[it] - step[3 + it] }
        }
        val res =
            poses.map { p ->
                val u = Vec3(s[0] * (p.x - b[0]), s[1] * (p.y - b[1]), s[2] * (p.z - b[2]))
                u.norm() - G
            }
        val rms = sqrt(res.sumOf { it * it } / res.size) / G * 1000
        val cal = AccelCalibration(Vec3(b[0], b[1], b[2]), Vec3(s[0], s[1], s[2]), rms, poses.size)
        if (s.any { it !in 0.9..1.1 } || cal.bias.norm() > 0.2 * G) {
            return null to localized("결과가 비정상입니다 (스케일 ${s.toList()}, 바이어스 ${cal.bias}). 다시 측정하세요", "Unexpected calibration (scale ${s.toList()}, bias ${cal.bias}). Measure again.")
        }
        if (poses.size > 6 && rms > 5.0) {
            return null to formatUs(localized("자세 간 불일치가 큽니다 (%.1f mg). 각 자세에서 더 가만히 두세요", "Poses differ by %.1f mg. Hold the pod still in each position."), rms)
        }
        return cal to describe(cal)
    }

    fun describe(c: AccelCalibration): String =
        formatUs(localized("가속도계 보정 (자세 %d개, 잔차 %s)\n  바이어스 mg: X %+.1f  Y %+.1f  Z %+.1f\n  스케일: X %.4f  Y %.4f  Z %.4f", "Accelerometer calibration (%d poses, residual %s)\n  Bias (mg) X %+.1f  Y %+.1f  Z %+.1f\n  Scale X %.4f  Y %.4f  Z %.4f"),
            c.poses,
            // Six poses fit six unknowns exactly. Extra poses allow a residual quality check.
            if (c.poses <= 6) localized("확인 불가: 비스듬한 자세를 1~2개 더 재면 검증됨", "Add one or two tilted poses to measure the residual") else formatUs("%.1f mg", c.residualMg),
            c.bias.x / G * 1000,
            c.bias.y / G * 1000,
            c.bias.z / G * 1000,
            c.scale.x,
            c.scale.y,
            c.scale.z,
        )
}
