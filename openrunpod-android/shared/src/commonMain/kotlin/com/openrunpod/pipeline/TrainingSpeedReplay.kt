package com.openrunpod.pipeline

import com.openrunpod.ml.ImuMetricPrediction
import com.openrunpod.ml.StrideMotion
import com.openrunpod.ml.TreadmillIncline

internal data class SpeedReplayPoint(
    val seconds: Double,
    val speedKmh: Double?,
    val metrics: ImuMetricPrediction? = null,
    val strideMotion: StrideMotion? = null,
    val isGap: Boolean = false,
)

internal data class SpeedReplaySeries(
    val title: String,
    val detail: String,
    val points: List<SpeedReplayPoint>,
    val meanKmh: Double?,
    val meanAbsoluteErrorKmh: Double?,
    val unavailableReason: String?,
    val metrics: ImuMetricPrediction? = null,
)

internal data class TrainingSpeedReplay(
    val durationSeconds: Double,
    val referenceKmh: Double?,
    val referenceGradePct: Double?,
    val cadenceRpm: Double?,
    val dynamics: ZuptReplayDynamics?,
    val series: List<SpeedReplaySeries>,
    val treadmillIncline: TreadmillIncline? = null,
    val targets: List<SpeedReplayPoint> = emptyList(),
)

internal data class ZuptReplayDynamics(
    val stepLengthM: Double,
    val groundContactMs: Double?,
    val footVerticalM: Double,
    val footVerticalRatioPct: Double,
    val strideLengthM: Double = stepLengthM * 2.0,
)
