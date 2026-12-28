package com.openrunpod.algo

import com.openrunpod.ml.MotionLabel

internal data class StairMeasurement(
    val measuredAtMs: Long,
    val motion: MotionLabel,
    val cadenceSpm: Double,
    val stepHeightM: Double?,
)

internal data class StairElevation(
    val ascentM: Double? = null,
    val descentM: Double? = null,
    val latestStepHeightM: Double? = null,
    val climbedSteps: Int = 0,
    val descendedSteps: Int = 0,
    val stepmillHeightM: Double? = null,
) {
    fun add(stride: Stride, motion: MotionLabel?): StairElevation {
        // A slow stride can span two risers. Reject near-flat strides and poor ZUPT integrations.
        val vertical = stride.vertM
        if (stride.satFrac > 0.01 || stride.residualV > 1.5) return this
        // The footpod measures one foot. A full stride represents two steps.
        stepmillHeightM?.let { height ->
            return copy(
                ascentM = (ascentM ?: 0.0) + 2 * height,
                latestStepHeightM = height,
                climbedSteps = climbedSteps + 2,
            )
        }
        return when {
            (motion == null || motion == MotionLabel.StairsUp) && vertical in 0.07..0.8 ->
                copy(ascentM = (ascentM ?: 0.0) + vertical, latestStepHeightM = vertical / 2, climbedSteps = climbedSteps + 2)
            (motion == null || motion == MotionLabel.StairsDown) && -vertical in 0.07..0.8 ->
                copy(descentM = (descentM ?: 0.0) - vertical, latestStepHeightM = -vertical / 2, descendedSteps = descendedSteps + 2)
            else -> this
        }
    }
}
