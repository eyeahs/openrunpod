package com.openrunpod.pipeline

import com.openrunpod.protocol.PodProtocol

data class LiveState(
    val n27aMps: Double? = null,
    val zuptMps: Double? = null, // 정적 분석 (ZUPT 원본)
    val mlMps: Double? = null,
    val workoutTreadmillMps: Double? = null,
    val mlGradePct: Double? = null,
    val mlTemporalSeconds: Int? = null,
    val mlSettingGradePct: Double? = null,
    val mlCadenceRpm: Double? = null,
    val imuReceivedAtMs: Long? = null,
    val cadenceSpm: Double? = null,
    val strides: Int = 0,
    val odrHz: Double = PodProtocol.NOMINAL_ODR_HZ,
    val odrConverged: Boolean = false,
    val unsupportedOdrHz: Double? = null,
    val lostPackets: Long = 0,
    val overruns: Long = 0,
    val workoutRawSession: String? = null,
    val gradeRawPct: Double? = null, // 보정 전 추정 경사 (30초 창)
    val gradeSePct: Double? = null, // 30초 평균의 표준오차 (표시값이 이 정도는 흔들림)
    val experimentalGait: String? = null,
    val experimentalGaitSupport: String? = null,
) {
    val measuredMps get() = mlMps.takeIf { mlTemporalSeconds == 8 }
}
