package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import kotlin.math.abs

internal data class GradeCaptureEvaluation(
    val flatMedian: Double,
    val inclineMedian: Double,
    val evaluations: List<GradeEvaluationStage>,
) {
    val gain get() = 2.0 / (inclineMedian - flatMedian)
}

internal data class GradeEvaluationStage(
    val sessionId: String,
    val role: GradeCaptureRole,
    val setting: Double,
    val windows: Int,
    val baselineMae: Double?,
    val offsetMae: Double?,
    val twoPointMae: Double?,
)

internal data class GradeReplayStage(
    val sessionId: String,
    val role: GradeCaptureRole,
    val setting: Double,
    val predictions: List<Double>,
)

internal fun compareGradeReplay(stages: List<GradeReplayStage>): GradeCaptureEvaluation {
    fun anchor(role: GradeCaptureRole, setting: Double): Double {
        val stage = stages.singleOrNull { it.role == role && it.setting == setting }
        val valid = stage?.predictions.orEmpty().filter(Double::isFinite).sorted()
        require(valid.size >= 8) { localized("${role.title} 기록에서 유효한 예측창이 8개 이상 필요합니다.", "${role.title} requires at least eight valid prediction windows.") }
        return (valid[(valid.size - 1) / 2] + valid[valid.size / 2]) / 2.0
    }
    val flat = anchor(GradeCaptureRole.AnchorFlat, 0.0)
    val incline = anchor(GradeCaptureRole.AnchorIncline, 2.0)
    require(incline - flat >= 0.5) { localized("0%와 2% 기준의 추정 경사 차이가 0.5%p 미만입니다.", "Estimates at 0% and 2% differ by less than 0.5 percentage points.") }
    val gain = 2.0 / (incline - flat)
    require(gain in 0.5..2.0) { localized("두 점 보정 배율이 실험 범위 0.5–2.0을 벗어났습니다.", "Two-point calibration gain is outside the experimental range of 0.5–2.0.") }
    val evaluations = stages.filter { it.role.isEvaluation }.map { stage ->
        val predictions = stage.predictions.filter(Double::isFinite)
        fun mae(transform: (Double) -> Double) =
            predictions.map { abs(transform(it) - stage.setting) }.average().takeIf(Double::isFinite)
        GradeEvaluationStage(
            stage.sessionId, stage.role, stage.setting, predictions.size,
            mae { it }, mae { it - flat }, mae { (it - flat) * gain },
        )
    }
    require(evaluations.isNotEmpty()) { localized("같은 속도의 독립 검증 기록이 필요합니다.", "An independent validation recording at the same speed is required.") }
    return GradeCaptureEvaluation(flat, incline, evaluations)
}
