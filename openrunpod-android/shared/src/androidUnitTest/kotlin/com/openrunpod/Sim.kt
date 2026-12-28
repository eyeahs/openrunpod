package com.openrunpod

import com.openrunpod.algo.ImuSample
import com.openrunpod.algo.Quat
import com.openrunpod.algo.Stride
import com.openrunpod.algo.StrideEstimator
import com.openrunpod.algo.Vec3
import java.util.Random
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin

/**
 * 합성 트레드밀 달리기.
 * 발: 정지(접지) → 사인 프로파일로 L만큼 전진 + 들어올림 + pitch 회전, 센서는 임의 각도로 장착.
 * 경사가 있으면 전진 방향이 벨트면을 따라 위로 기울어진다.
 * accBias/accScale은 센서 좌표계 가속도계 오차 (실제 MEMS의 영점·감도 오차).
 */
object Sim {
    const val G = 9.80665

    data class Cfg(
        val speedMps: Double,
        val cadenceSpm: Double = 170.0,
        val seconds: Double = 60.0,
        val odrHz: Double = 833.0,
        val seed: Long = 1,
        val gradePct: Double = 0.0,
        val accNoise: Double = 0.05,
        val gyroNoise: Double = 0.01,
        val gyroBias: Vec3 = Vec3(0.02, -0.03, 0.01),
        val accBias: Vec3 = Vec3.ZERO,
        val accScale: Vec3 = Vec3(1.0, 1.0, 1.0),
        val mountAngle: Double = 0.7,
        val startIndex: Long = 0,
        val stanceSec: Double = 0.15, // 달리기 ~0.15, 걷기 ~0.5
        /**
         * 걸음 주기의 걸음 간 흔들림 (표준편차 비율). 실제 보행은 1~3%.
         * 0이면 주기가 샘플 간격의 정수배일 때(예: 120 spm @833 Hz) 가속도 불연속이 매번 같은 샘플 위상에
         * 걸려 경사가 0.9% 틀어지는 인공물이 생긴다.
         */
        val strideJitter: Double = 0.015,
    )

    fun samples(c: Cfg): Sequence<ImuSample> =
        sequence {
            val rnd = Random(c.seed)
            val dt = 1.0 / c.odrHz
            val jit = Random(c.seed + 1000)

            fun nextPeriod() = 120.0 / c.cadenceSpm * (1 + c.strideJitter * jit.nextGaussian().coerceIn(-2.5, 2.5))
            val stance = c.stanceSec
            var period = nextPeriod()
            var strideStart = 0.0
            val lift = 0.12
            val pitchAmp = 1.2
            val mount = Quat.axisAngle(Vec3(0.3, 1.0, 0.2), c.mountAngle)
            val th = atan(c.gradePct / 100)
            val ux = cos(th)
            val uz = sin(th)
            val n = (c.seconds * c.odrHz).toInt()
            for (i in 0 until n) {
                val t = i * dt
                while (t - strideStart >= period) {
                    strideStart += period
                    period = nextPeriod()
                }
                val tin = t - strideStart
                val swing = period - stance
                val length = c.speedMps * period
                var aNav = Vec3.ZERO
                var pitch = 0.0
                var pitchRate = 0.0
                if (tin >= stance) {
                    val tau = (tin - stance) / swing
                    val w = 2 * PI / swing
                    val along = length / swing * w * sin(2 * PI * tau)
                    aNav = Vec3(along * ux, 0.0, along * uz + lift / 2 * w * w * cos(2 * PI * tau))
                    pitch = pitchAmp * sin(2 * PI * tau)
                    pitchRate = pitchAmp * w * cos(2 * PI * tau)
                }
                val qNs = Quat.axisAngle(Vec3(0.0, 1.0, 0.0), pitch) * mount
                val f = qNs.conjugate().rotate(aNav + Vec3(0.0, 0.0, G))
                val omega = mount.conjugate().rotate(Vec3(0.0, pitchRate, 0.0))
                val fe = Vec3(f.x * c.accScale.x, f.y * c.accScale.y, f.z * c.accScale.z) + c.accBias
                val acc = fe + Vec3(rnd.nextGaussian(), rnd.nextGaussian(), rnd.nextGaussian()) * c.accNoise
                val gyro = omega + c.gyroBias + Vec3(rnd.nextGaussian(), rnd.nextGaussian(), rnd.nextGaussian()) * c.gyroNoise
                yield(ImuSample(c.startIndex + i, gyro, acc, false))
            }
        }

    fun strides(
        c: Cfg,
        map: (ImuSample) -> ImuSample = { it },
    ): List<Stride> {
        val est = StrideEstimator()
        val dt = 1.0 / c.odrHz
        return samples(c).mapNotNull { est.push(map(it), dt) }.toList()
    }

    fun strides(
        speedMps: Double,
        seconds: Double = 60.0,
        seed: Long = 1,
        gradePct: Double = 0.0,
    ) = strides(Cfg(speedMps, seconds = seconds, seed = seed, gradePct = gradePct))

    /** 책상 위에 놓인 정지 자세: 위를 향한 방향 up(센서 좌표)으로 중력이 보임 */
    fun staticSamples(
        up: Vec3,
        seconds: Double,
        c: Cfg,
        startIndex: Long,
        rnd: Random,
    ): List<ImuSample> {
        val f = up.normalized() * G
        val fe = Vec3(f.x * c.accScale.x, f.y * c.accScale.y, f.z * c.accScale.z) + c.accBias
        return List((seconds * c.odrHz).toInt()) { i ->
            ImuSample(
                startIndex + i,
                c.gyroBias + Vec3(rnd.nextGaussian(), rnd.nextGaussian(), rnd.nextGaussian()) * 0.003,
                fe + Vec3(rnd.nextGaussian(), rnd.nextGaussian(), rnd.nextGaussian()) * 0.012,
                false,
            )
        }
    }
}
