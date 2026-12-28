package com.openrunpod.algo

import com.openrunpod.platform.formatUs
import com.openrunpod.platform.toRadians
import com.openrunpod.ml.Ridge
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * 가속도계 축별 바이어스·스케일 보정: a_corr = scale ∘ (a_raw − bias)
 *
 * 왜 필요한가: 바이어스가 10 mg만 있어도 장착 방향과 속도에 따라 경사가 0.3~0.7% 틀어진다
 * (합성 데이터). LSM6 계열의 공장 영점 오차는 ±40 mg까지 가능하다.
 * 센서 자체를 먼저 보정하면 포드를 다시 달 때 장착 방향에 따라 영점이 달라지는 현상을 줄일 수 있다.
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
 * 6면 정지 자세 보정.
 * 포드를 책상 위에 각 면(±X, ±Y, ±Z가 위)으로 차례로 놓고 몇 초씩 가만히 둔다.
 * 정지 구간을 자동 검출해 자세별 평균 가속도를 모으고, |scale ∘ (a − bias)| = g 를 가우스-뉴턴으로 푼다.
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
        /** 위를 향한 축 이름 (중력 반대 방향으로 가장 큰 성분) */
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

        /** 비스듬한 검증 자세는 6면 수집 진행에 포함하지 않는다. */
        val alignedFace: String?
            get() {
                val dominant = maxOf(abs(meanAcc.x), abs(meanAcc.y), abs(meanAcc.z))
                return face.takeIf { dominant > 0.906 * meanAcc.norm() }
            }

        val verifiesCalibration: Boolean get() = AccelVerificationPose.matches(meanAcc)
    }

    private val win = (odrHz * 0.25).toInt().coerceAtLeast(20) // 0.25 s 창으로 정지 여부 판단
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
            // 창 전체가 정지일 때 창에서 가장 오래된 샘플을 더한다.
            // 이렇게 하면 집어 드는 순간의 움직임(창 끝부분)이 평균에 섞이지 않는다.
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
        // 가속도 흔들림 < 약 10 mg RMS (센서 노이즈는 3축 합 3~4 mg), 자이로 흔들림 < 1.7 °/s RMS.
        // 자이로 평균값은 보지 않는다: 영점 오차가 ±10 °/s까지 나올 수 있어서 평균으로는 정지를 판단할 수 없음
        return m.takeIf { varA < 0.10 * 0.10 && varG < 0.03 * 0.03 }
    }

    /** 같은 면을 다시 재면 새 값으로 교체 (방향이 25° 안쪽이면 같은 자세) */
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

    /** 실패하면 (null, 이유) */
    fun fit(poses: List<Vec3>): Pair<AccelCalibration?, String> {
        if (poses.size < 6) return null to "자세가 ${poses.size}개뿐입니다 (6면 모두 필요)"
        // 각 축이 위·아래 양쪽으로 충분히 기울어진 자세가 있어야 바이어스와 스케일을 분리할 수 있음
        for ((name, sel) in listOf<Pair<String, (Vec3) -> Double>>("X" to { it.x }, "Y" to { it.y }, "Z" to { it.z })) {
            if (poses.none { sel(it) > 0.6 * G } || poses.none { sel(it) < -0.6 * G }) {
                return null to "$name 축의 위/아래 자세가 모두 필요합니다"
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
            return null to "결과가 비정상입니다 (스케일 ${s.toList()}, 바이어스 ${cal.bias}). 다시 측정하세요"
        }
        if (poses.size > 6 && rms > 5.0) {
            return null to formatUs("자세 간 불일치가 큽니다 (%.1f mg). 각 자세에서 더 가만히 두세요", rms)
        }
        return cal to describe(cal)
    }

    fun describe(c: AccelCalibration): String =
        formatUs("가속도계 보정 (자세 %d개, 잔차 %s)\n  바이어스 mg: X %+.1f  Y %+.1f  Z %+.1f\n  스케일: X %.4f  Y %.4f  Z %.4f",
            c.poses,
            // 미지수가 6개라 자세 6개로는 항상 딱 맞는다 → 잔차로 품질을 확인하려면 자세가 더 필요
            if (c.poses <= 6) "확인 불가: 비스듬한 자세를 1~2개 더 재면 검증됨" else formatUs("%.1f mg", c.residualMg),
            c.bias.x / G * 1000,
            c.bias.y / G * 1000,
            c.bias.z / G * 1000,
            c.scale.x,
            c.scale.y,
            c.scale.z,
        )
}
