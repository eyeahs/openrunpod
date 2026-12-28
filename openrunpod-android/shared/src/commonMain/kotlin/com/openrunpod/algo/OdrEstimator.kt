package com.openrunpod.algo

import com.openrunpod.protocol.PodProtocol

/**
 * IMU 실제 ODR 추정.
 * 패킷의 (syncSampleIndex, syncTimeUs) 쌍을 최소제곱 직선으로 맞춰 샘플당 시간을 구한다.
 * IMU 내부 발진기는 공칭 833 Hz에서 수 % 벗어날 수 있고, 이 오차는 속도에 그대로 곱해진다.
 */
class OdrEstimator(
    private val initialHz: Double = PodProtocol.NOMINAL_ODR_HZ,
) {
    private var lastRawT = -1L
    private var tOffset = 0L
    private var idx0 = -1L
    private var t0 = 0L
    private var n = 0L
    private var sx = 0.0
    private var sy = 0.0
    private var sxx = 0.0
    private var sxy = 0.0
    private var spanSec = 0.0

    var odrHz: Double = initialHz.takeIf(PodProtocol::supportsSourceOdr) ?: PodProtocol.NOMINAL_ODR_HZ
        private set
    val dt: Double get() = 1.0 / odrHz
    val spanSeconds: Double get() = spanSec
    var measuredHz: Double? = null
        private set
    val unsupportedRate: Double? get() = measuredHz?.takeUnless(PodProtocol::supportsSourceOdr)
    val isConverged: Boolean get() = spanSec >= MIN_SPAN_SEC && measuredHz?.let(PodProtocol::supportsSourceOdr) == true

    /** 기기 재부팅 등으로 인덱스/시계가 리셋됐을 때. 마지막 추정값은 유지 */
    fun reset() {
        lastRawT = -1
        tOffset = 0
        idx0 = -1
        n = 0
        sx = 0.0
        sy = 0.0
        sxx = 0.0
        sxy = 0.0
        spanSec = 0.0
        measuredHz = null
    }

    fun add(
        syncIndex: Long,
        syncTimeUsRaw: Long,
    ) {
        if (lastRawT >= 0 && syncTimeUsRaw < lastRawT) tOffset += 1L shl 32 // micros() wrap
        lastRawT = syncTimeUsRaw
        val t = syncTimeUsRaw + tOffset
        if (idx0 < 0) {
            idx0 = syncIndex
            t0 = t
        }
        // 큰 값끼리의 제곱합 정밀도 문제를 피하려고 첫 점 기준 상대값 사용
        val x = (syncIndex - idx0).toDouble()
        val y = (t - t0) / 1e6
        n++
        sx += x
        sy += y
        sxx += x * x
        sxy += x * y
        spanSec = y
        if (spanSec >= 1.0) {
            val den = n * sxx - sx * sx
            if (den > 0) {
                val secPerSample = (n * sxy - sx * sy) / den
                val hz = 1.0 / secPerSample
                measuredHz = hz.takeIf { it.isFinite() && it > 0 }
                if (PodProtocol.supportsSourceOdr(hz)) odrHz = hz
            }
        }
    }

    companion object {
        const val MIN_SPAN_SEC = 20.0
    }
}
