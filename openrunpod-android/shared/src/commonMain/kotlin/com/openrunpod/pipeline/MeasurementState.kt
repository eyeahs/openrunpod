package com.openrunpod.pipeline

import com.openrunpod.protocol.PodProtocol

enum class MlReadingStatus { Collecting, Ready, Unavailable, InferenceFailed, Interrupted, Stairs }

data class LiveState(
    val n27aMps: Double? = null,
    val zuptMps: Double? = null, // Static analysis (raw ZUPT)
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
    val gradeRawPct: Double? = null, // Uncorrected grade estimate over 30 seconds
    val gradeSePct: Double? = null, // Standard error of the 30-second mean, indicating expected display variation
    val experimentalGait: String? = null,
    val experimentalGaitSupport: String? = null,
    val mlStatus: MlReadingStatus = MlReadingStatus.Collecting,
    val mlCollectedSeconds: Int = 0,
) {
    val measuredMps get() = mlMps.takeIf { mlTemporalSeconds == 8 }
}
