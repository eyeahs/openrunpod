package com.openrunpod.algo

import kotlin.math.abs
import kotlin.math.sqrt

/** 단위 변환을 마친 IMU 샘플. gyro: rad/s, acc: m/s² (비력, 정지 시 +g) */
class ImuSample(
    val index: Long,
    val gyro: Vec3,
    val acc: Vec3,
    val saturated: Boolean,
)

/** 한 발의 한 걸음(ZV → 다음 ZV) 분석 결과 */
data class Stride(
    val startIndex: Long,
    val endIndex: Long,
    val timeSec: Double,
    val lengthM: Double, // 3D 이동 거리 (경사 트레드밀에서도 벨트면 기준 거리)
    val horizM: Double,
    val vertM: Double,
    val peakGyro: Double, // rad/s
    val peakAccG: Double,
    val satFrac: Double, // 포화 샘플 비율
    val residualV: Double, // 보정 전 걸음 끝 잔류 속도 (m/s). 클수록 적분 품질 나쁨
    val lowGyroFrac: Double, // 회전이 거의 없는 샘플 비율 (접지 시간 대리 지표)
    val groundContactMs: Double? = null, // 저에너지 접지 구간 기반 추정. 충격/발 구름 구간은 검증 필요
) {
    val zuptSpeed: Double get() = lengthM / timeSec
    val cadenceSpm: Double get() = 120.0 / timeSec // 한 발 주기 → 양발 기준 걸음/분
}

/**
 * ZUPT(Zero-Velocity Update) 기반 보폭 추정 = "정적 분석".
 *
 * 1. 저에너지 접촉 구간의 가장 안정적인 내부 자세를 지지 기준점(ZV)으로 사용
 *    (트레드밀에서는 벨트 기준 좌표계에서 정지 → 같은 원리로 동작)
 * 2. ZV에서 중력 방향으로 자세를 초기화하고 다음 ZV까지 자이로로 자세 적분
 * 3. 가속도를 항법 좌표계로 돌려 중력 제거 후 속도 적분
 * 4. 다음 ZV의 잔류 속도를 선형으로 빼서 드리프트 보정 → 위치 적분 → 보폭
 */
class StrideEstimator(
    private val cfg: Config = Config(),
    private val onTrajectory: ((StrideTrajectory) -> Unit)? = null,
) {
    internal fun replayDetectedContacts(
        samples: List<ImuSample>, dt: Double, contacts: List<IntRange>,
    ): List<Stride> = strict.replayDetectedContacts(samples, dt, contacts)

    data class Config(
        val windowSamples: Int = 15, // ZV 에너지 창 (~18 ms @833 Hz)
        val zvGyroRms: Double = 1.2, // rad/s
        val zvAccRms: Double = 3.0, // m/s², ||a|-g|
        val minStrideSec: Double = 0.45, // 한 발 주기 하한
        val maxStrideSec: Double = 1.6,
        val maxStillSec: Double = 1.5, // 정지 구간이 이보다 길면 접지가 아니라 서 있는 것 (걷기 접지는 ~0.7 s)
        val confirmSec: Double = 0.2, // 정지 구간이 끝나고 이만큼 지나면 ZV 확정
        val mergeGapSamples: Int = 12, // 이보다 짧게 끊긴 정지 구간은 하나로 봄
        val minRunSamples: Int = 3,
        val minSwingGyro: Double = 4.0, // rad/s, 이보다 약하면 달리기가 아님(정지/제자리)
        val lowGyroThr: Double = 1.0, // rad/s
        val minLengthM: Double = 0.2,
        val maxLengthM: Double = 4.0,
        val refineMidstance: Boolean = false,
    )

    private var trajectory: StrideTrajectory? = null
    private val collectTrajectory = onTrajectory?.let { { result: StrideTrajectory -> trajectory = result } }
    private val strict = StrideContactDetector(cfg, collectTrajectory)
    private val shortContact = if (cfg.copy(refineMidstance = false) == Config()) StrideContactDetector(SHORT_CONTACT.copy(refineMidstance = cfg.refineMidstance), collectTrajectory, adaptiveContact = true) else null
    private var nextIndex = -1L
    private var lastStrictSample = -1L
    private var lastStrideEnd = -1L
    private var previousShortStride: Stride? = null
    private var consecutiveShortStrides = 0

    var captureTrajectory: Boolean = onTrajectory != null
        set(value) {
            field = value
            strict.captureTrajectory = value
            shortContact?.captureTrajectory = value
        }

    val bufferedSamples get() = maxOf(strict.bufferedSamples, shortContact?.bufferedSamples ?: 0)
    val gyroBias get() = strict.gyroBias
    val gravity get() = strict.gravity

    fun reset() {
        strict.reset()
        resetShortContact()
        nextIndex = -1L
        lastStrictSample = -1L
        lastStrideEnd = -1L
        trajectory = null
    }

    fun push(sample: ImuSample, dt: Double): Stride? {
        if (nextIndex >= 0 && sample.index != nextIndex) reset()
        nextIndex = sample.index + 1
        trajectory = null

        strict.push(sample, dt)?.let { stride ->
            lastStrictSample = sample.index
            resetShortContact()
            return publish(stride)
        }
        if (lastStrictSample >= 0 && (sample.index - lastStrictSample) * dt <= cfg.maxStrideSec) return null

        val stride = shortContact?.push(sample, dt) ?: return null
        val previous = previousShortStride
        val consecutive = previous != null && previous.endIndex == stride.startIndex &&
            abs(stride.timeSec - previous.timeSec) <= previous.timeSec * 0.12
        consecutiveShortStrides = if (consecutive) consecutiveShortStrides + 1 else 1
        previousShortStride = stride
        return if (consecutiveShortStrides >= 3) publish(stride) else null
    }

    private fun publish(stride: Stride): Stride? {
        if (stride.startIndex < lastStrideEnd) return null
        lastStrideEnd = stride.endIndex
        trajectory?.let { onTrajectory?.invoke(it) }
        return stride
    }

    private fun resetShortContact() {
        shortContact?.reset()
        previousShortStride = null
        consecutiveShortStrides = 0
    }

    private companion object {
        // A rotating foot can pass through a short support phase even when the 15-sample RMS is high.
        // The 1 s limit and the consecutive-cycle check reject missed-contact double periods.
        val SHORT_CONTACT = Config(windowSamples = 5, zvGyroRms = 8.0, zvAccRms = 10.0, maxStrideSec = 1.0)
    }
}

private class StrideContactDetector(
    private val cfg: StrideEstimator.Config,
    private val onTrajectory: ((StrideTrajectory) -> Unit)?,
    private val adaptiveContact: Boolean = false,
) {
    var captureTrajectory: Boolean = onTrajectory != null
    private val buf = ArrayList<ImuSample>(2048)
    private val contactWindow = ContactEnergyWindow(cfg.windowSamples)
    private var swingEnergy = 0.0

    /** 버퍼에 쌓인 샘플 수 (테스트·진단용) */
    val bufferedSamples: Int get() = buf.size
    private var bufStart = 0L

    private var lastZv = -1L
    private var lastZvAcc = Vec3.ZERO

    /** Each candidate is already averaged over an IMU window. */
    private data class SupportWindow(val index: Long, val acceleration: Vec3, val energy: Double)

    private class Run {
        var start = -1L
        var end = -1L
        var count = 0
        var acc = Vec3.ZERO
        var gyro = Vec3.ZERO
        private val windows = ArrayList<SupportWindow>()

        fun add(
            center: Long,
            accMean: Vec3,
            gyroMean: Vec3,
            energy: Double,
        ) {
            if (count == 0) start = center
            end = center
            count++
            acc += accMean
            gyro += gyroMean
            windows += SupportWindow(center, accMean, energy)
        }

        fun reference(): Pair<Long, Vec3> {
            val middle = (start + end) / 2
            val edge = (end - start) / 5
            val central = windows.filter { it.index in (start + edge)..(end - edge) }
            val midpoint = central.minByOrNull { kotlin.math.abs(it.index - middle) }
            val quietest = central.minByOrNull { it.energy }
            // Suzuki et al. choose an acceleration minimum within contact. Here joint
            // gyro/acceleration energy and the inner contact interval reject impact edges.
            return if (midpoint != null && quietest != null && quietest.energy + 0.05 < midpoint.energy) {
                quietest.index to quietest.acceleration
            } else {
                middle to (acc * (1.0 / count))
            }
        }
    }

    private var cur = Run()
    private var best = Run()

    var gyroBias: Vec3 = Vec3.ZERO
        private set
    var gravity: Double = 9.80665
        private set
    private var biasInitialized = false

    fun reset() {
        buf.clear()
        contactWindow.reset()
        swingEnergy = 0.0
        lastZv = -1
        clearCandidate()
    }

    fun replayDetectedContacts(samples: List<ImuSample>, dt: Double, contacts: List<IntRange>): List<Stride> {
        reset()
        if (samples.isEmpty()) return emptyList()
        bufStart = samples.first().index
        buf.addAll(samples)
        return buildList {
            for (contact in contacts) {
                val run = Run()
                for (i in contact) {
                    val sample = samples[i]
                    run.add(sample.index, sample.acc, sample.gyro, sample.gyro.dot(sample.gyro))
                }
                val (zv, acceleration) = supportReference(run)
                if (lastZv >= 0) integrate(lastZv, zv, dt, (contact.last - contact.first) * dt)?.let(::add)
                updateCalibration(run.gyro * (1.0 / run.count), acceleration)
                lastZv = zv
                lastZvAcc = acceleration
            }
        }.also { reset() }
    }

    /** 샘플 하나를 넣고, 걸음이 확정되면 결과를 반환 */
    fun push(
        s: ImuSample,
        dt: Double,
    ): Stride? {
        if (buf.isEmpty()) bufStart = s.index
        buf.add(s)

        contactWindow.push(s)
        // Smooth over multiple stance/swing phases so stronger motion widens the short-window search slowly.
        val strongSwing = if (adaptiveContact) {
            swingEnergy += (s.gyro.dot(s.gyro) - swingEnergy) * (dt / 1.5).coerceAtMost(1.0)
            ((sqrt(swingEnergy) - 13.0) / 0.9).coerceIn(0.0, 1.0)
        } else 0.0
        if (!contactWindow.full) return null
        val w = cfg.windowSamples
        val e = contactWindow.energy(gyroBias, gravity, cfg.zvGyroRms + 2.0 * strongSwing, cfg.zvAccRms + 6.0 * strongSwing)
        val center = s.index - w / 2

        val minSep = (cfg.minStrideSec / dt).toLong()
        val eligible = lastZv < 0 || center - lastZv >= minSep
        if (eligible && e < 1.0) {
            if (cur.count > 0 && center - cur.end > cfg.mergeGapSamples) finishRun()
            cur.add(center, contactWindow.acceleration * (1.0 / w), contactWindow.rotation * (1.0 / w), e)
            if (cur.count > cfg.maxStillSec / dt) {
                // 서 있음(또는 책상 위): 걸음이 아니므로 기준점을 버리고 버퍼를 비운다.
                // 이 처리가 없으면 정지해 있는 동안 버퍼가 끝없이 자란다.
                // 긴 정지 구간은 자이로 바이어스·중력 추정에 가장 좋은 데이터이므로 반영.
                updateCalibration(cur.gyro * (1.0 / cur.count), cur.acc * (1.0 / cur.count))
                lastZv = -1
                clearCandidate()
                trimTo(s.index - w)
                return null
            }
        }
        val lastLow = maxOf(cur.end, best.end)
        val hasRun = cur.count > 0 || best.count > 0

        var out: Stride? = null
        if (hasRun && center - lastLow >= (cfg.confirmSec / dt).toLong()) {
            finishRun()
            if (best.count >= cfg.minRunSamples) {
                val (zv, zvAcc) = supportReference(best)
                val zvGyro = best.gyro * (1.0 / best.count)
                if (lastZv >= 0) out = integrate(lastZv, zv, dt, (best.end - best.start + cfg.windowSamples) * dt)
                updateCalibration(zvGyro, zvAcc)
                lastZv = zv
                lastZvAcc = zvAcc
                trimTo(lastZv - w)
            }
            clearCandidate()
        } else if (lastZv >= 0 && !hasRun && center - lastZv > (cfg.maxStrideSec / dt).toLong()) {
            lastZv = -1 // 동기 상실: 다음 ZV부터 다시
            trimTo(s.index - w)
        } else if (lastZv < 0 && !hasRun && buf.size > w * 8) {
            trimTo(s.index - w)
        }
        return out
    }

    // Adapt Wu et al.'s mid-stance search to the detected low-energy support interval.
    // Project onto its local horizontal plane so shoe mounting yaw is immaterial.
    private fun supportReference(run: Run): Pair<Long, Vec3> {
        if (!cfg.refineMidstance) return run.reference()
        val span = (run.end - run.start + 1).toInt()
        val width = (span * 0.3).toInt()
        val edge = span / 10
        val first = (run.start - bufStart).toInt() + edge
        val last = (run.end - bufStart).toInt() - edge
        if (width < 3 || first < 0 || last >= buf.size || run.count != span) return run.reference()
        val vertical = run.acc.normalized()
        var acceleration = Vec3.ZERO
        var horizontalSquares = 0.0
        var gyroEnergy = 0.0
        fun accumulate(sample: ImuSample, sign: Double) {
            val a = sample.acc
            val along = a.dot(vertical)
            val rotation = sample.gyro - gyroBias
            acceleration += a * sign
            horizontalSquares += sign * (a.dot(a) - along * along)
            gyroEnergy += sign * rotation.dot(rotation)
        }
        var bestScore = Double.POSITIVE_INFINITY
        var bestCenter = first
        var bestGravity = Vec3.ZERO
        for (i in first..last) {
            accumulate(buf[i], 1.0)
            if (i >= first + width) accumulate(buf[i - width], -1.0)
            if (i < first + width - 1) continue
            val mean = acceleration * (1.0 / width)
            val along = mean.dot(vertical)
            val variance = (horizontalSquares / width - mean.dot(mean) + along * along).coerceAtLeast(0.0)
            val score = gyroEnergy / (width * cfg.zvGyroRms * cfg.zvGyroRms) +
                variance / (cfg.zvAccRms * cfg.zvAccRms)
            val center = i - width / 2
            if (score < bestScore - 1e-8 ||
                (abs(score - bestScore) <= 1e-8 && abs(2 * center - first - last) < abs(2 * bestCenter - first - last))) {
                bestScore = score
                bestCenter = center
                bestGravity = mean
            }
        }
        return (bufStart + bestCenter) to bestGravity
    }

    private fun finishRun() {
        if (cur.count > best.count) best = cur
        cur = Run()
    }

    private fun clearCandidate() {
        cur = Run()
        best = Run()
    }

    /** 정지 구간 평균으로 자이로 바이어스와 국소 중력 크기를 천천히 갱신 */
    private fun updateCalibration(
        gyroMean: Vec3,
        accMean: Vec3,
    ) {
        if (gyroMean.norm() < 0.5) {
            gyroBias = if (!biasInitialized) gyroMean else gyroBias * 0.9 + gyroMean * 0.1
            biasInitialized = true
        }
        val g = accMean.norm()
        if (g in 8.5..11.0) gravity = gravity * 0.95 + g * 0.05
    }

    private fun trimTo(newStart: Long) {
        val drop = (newStart - bufStart).toInt()
        if (drop <= 0) return
        if (drop >= buf.size) {
            buf.clear()
        } else {
            buf.subList(0, drop).clear()
        }
        bufStart += drop
    }

    private fun integrate(
        ia: Long,
        ib: Long,
        dt: Double,
        contactSec: Double,
    ): Stride? {
        val i0 = (ia - bufStart).toInt()
        val i1 = (ib - bufStart).toInt()
        if (i0 < 0 || i1 >= buf.size || i1 <= i0) return null
        val n = i1 - i0
        val t = n * dt
        if (t < cfg.minStrideSec || t > cfg.maxStrideSec) return null

        var q = Quat.fromTo(lastZvAcc, Vec3.EZ) // 중력 방향을 +z로 정렬 (yaw는 임의)
        val gNav = Vec3.EZ * gravity
        var v = Vec3.ZERO
        val velocities = onTrajectory?.takeIf { captureTrajectory }?.let { ArrayList<Vec3>(n + 1).apply { add(Vec3.ZERO) } }
        var vSum = Vec3.ZERO // Σ (v_k + v_{k+1}) / 2  (사다리꼴)
        var peakGyro = 0.0
        var peakAcc = 0.0
        var sat = 0
        var low = 0

        // 자세·속도·위치를 모두 사다리꼴로 적분.
        // 1차(왼쪽 합) 적분은 회전이 빠른 스윙 구간에서 자세가 반 샘플 늦어져
        // 전진 가속도가 수직으로 새고, 경사 오프셋을 만들 수 있다.
        var omegaPrev = buf[i0].gyro - gyroBias
        var aPrev = q.rotate(buf[i0].acc) - gNav
        for (k in i0 until i1) {
            val x = buf[k]
            val wn = omegaPrev.norm()
            if (wn > peakGyro) peakGyro = wn
            if (wn < cfg.lowGyroThr) low++
            val an = x.acc.norm()
            if (an > peakAcc) peakAcc = an
            if (x.saturated) sat++

            val nx = buf[k + 1]
            val omegaNext = nx.gyro - gyroBias
            q = q.integrate((omegaPrev + omegaNext) * 0.5, dt)
            val aNext = q.rotate(nx.acc) - gNav
            val vNext = v + (aPrev + aNext) * (0.5 * dt)
            vSum += (v + vNext) * 0.5
            v = vNext
            velocities?.add(v)
            omegaPrev = omegaNext
            aPrev = aNext
        }

        // 잔류 속도를 시간에 비례해 빼는 선형 드리프트 보정:
        // Σ_{k=0..n-1} ((v_k + v_{k+1})/2 − v_n (k + 1/2)/n) dt = (Σ − v_n n/2) dt
        val d = (vSum - v * (n / 2.0)) * dt
        val length = d.norm()
        if (peakGyro < cfg.minSwingGyro) return null
        if (length < cfg.minLengthM || length > cfg.maxLengthM) return null

        val stride =
            Stride(
                startIndex = ia,
                endIndex = ib,
                timeSec = t,
                lengthM = length,
                horizM = sqrt(d.x * d.x + d.y * d.y),
                vertM = d.z,
                peakGyro = peakGyro,
                peakAccG = peakAcc / 9.80665,
                satFrac = sat.toDouble() / n,
                residualV = v.norm(),
                lowGyroFrac = low.toDouble() / n,
                groundContactMs = if (adaptiveContact) null else contactSec.coerceIn(0.0, t) * 1000.0,
            )
        if (velocities != null) {
            var position = Vec3.ZERO
            val points = ArrayList<Vec3>(n + 1).apply { add(position) }
            for (k in 0 until n) {
                val correctedStart = velocities[k] - v * (k.toDouble() / n)
                val correctedEnd = velocities[k + 1] - v * ((k + 1.0) / n)
                position += (correctedStart + correctedEnd) * (0.5 * dt)
                points.add(position)
            }
            onTrajectory?.invoke(StrideTrajectory.aligned(stride, points))
        }
        return stride
    }
}
