package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import com.openrunpod.algo.AccelCalibration
import com.openrunpod.algo.ImuCadenceEstimator
import com.openrunpod.algo.Stride
import com.openrunpod.algo.StrideEstimator
import com.openrunpod.ml.ImuMetricPrediction
import com.openrunpod.ml.NeuralStrideModel
import com.openrunpod.protocol.ImuConverter
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import kotlin.math.abs

internal object TrainingSpeedReplayReader {
    suspend fun replay(dir: File, model: NeuralStrideModel?): TrainingSpeedReplay {
        val context = currentCoroutineContext()
        val recording = ImuTrainingRecording(dir)
        val corrections = recording.corrections
        val labels = recording.labels
        val referenceKmh = labels.events.firstOrNull()?.labelKmh
        require(referenceKmh != null && referenceKmh.isFinite() && referenceKmh > 0.0 &&
            labels.voids.isEmpty() && labels.events.all { it.labelKmh == referenceKmh }) {
            localized("기록의 기준 속도 라벨을 확인할 수 없습니다.", "Reference speed label missing.")
        }
        val points = mutableListOf<SpeedReplayPoint>()
        var elapsed = 0.0
        val predictor = ImuSpeedPredictor(onMotion = { motion ->
            points += SpeedReplayPoint(
                elapsed,
                motion?.speedMps?.times(3.6),
                motion?.let { ImuMetricPrediction(it.gradePct, it.cadenceRpm) },
                motion,
            )
        }).apply {
            this.model = model
            incline = recording.treadmillIncline
        }
        val converter = ImuConverter(corrections.accel ?: AccelCalibration.IDENTITY, corrections.gyroCalibration)
        val strides = mutableListOf<Stride>()
        val vertical = mutableListOf<Double>()
        val verticalRatios = mutableListOf<Double>()
        val estimator = StrideEstimator(onTrajectory = { trajectory ->
            val excursion = trajectory.footVerticalExcursionM
            vertical += excursion
            verticalRatios += excursion / (trajectory.stride.lengthM / 2.0) * 100.0
        })
        val cadence = ImuCadenceEstimator()
        recording.forEachSample { index, axes, dt, gap ->
            context.ensureActive()
            if (gap) {
                predictor.reset()
                estimator.reset()
                cadence.interrupt()
                points += SpeedReplayPoint(elapsed, null, isGap = true)
            }
            elapsed += dt
            val gyro = axes.gyroLsb(0)
            val accel = axes.accelLsb(0)
            cadence.push(gyro, dt)
            predictor.push(accel, gyro, dt)
            estimator.push(converter.sample(index, axes, 0), dt)?.let(strides::add)
        }
        val strideSeconds = strides.sumOf(Stride::timeSec)
        val cadenceRpm = if (strideSeconds > 0.0) strides.size * 60.0 / strideSeconds else cadence.estimateRpm()
        val dynamics = if (strides.isEmpty()) null else ZuptReplayDynamics(
            stepLengthM = strides.map { it.lengthM / 2.0 }.average(),
            groundContactMs = strides.mapNotNull(Stride::groundContactMs).average().takeIf(Double::isFinite),
            footVerticalM = vertical.average(),
            footVerticalRatioPct = verticalRatios.average(),
        )
        val speeds = points.mapNotNull(SpeedReplayPoint::speedKmh)
        val series = SpeedReplaySeries(
            TREADMILL_STRIDE_TITLE,
            localized("최근 2초의 6축 IMU 특징과 원시 가속도 벡터의 최대 저크, 초기 경사각(°), 트레드밀 설정 경사(%)를 사용합니다. ", "Uses two seconds of six-axis IMU features, peak raw acceleration jerk, base angle (°) and treadmill setting (%). ") +
                localized("이 기록과 같은 속도·설정 경사의 학습 기록은 평가에서 제외합니다.", "Training records matching this speed and grade are excluded from evaluation."),
            points,
            speeds.average().takeIf(Double::isFinite),
            speeds.map { abs(it - referenceKmh) }.average().takeIf(Double::isFinite),
            when {
                recording.treadmillIncline == null -> localized("기록의 초기 각도 또는 설정 경사를 확인할 수 없습니다.", "Base angle or grade setting is missing.")
                model == null -> localized("보폭과 경사 입력이 확인된 학습 기록이 부족합니다.", "More training data with stride length and grade is needed.")
                speeds.isEmpty() -> localized("이 기록에서 속도를 산출하지 못했습니다.", "Could not estimate speed for this recording.")
                else -> null
            },
            ImuMetricPrediction(
                points.mapNotNull { it.metrics?.gradePct }.average().takeIf(Double::isFinite),
                points.mapNotNull { it.metrics?.cadenceRpm }.average().takeIf(Double::isFinite),
            ),
        )
        return TrainingSpeedReplay(elapsed, referenceKmh, recording.referenceGradePct, cadenceRpm, dynamics, listOf(series), recording.treadmillIncline)
    }
}
