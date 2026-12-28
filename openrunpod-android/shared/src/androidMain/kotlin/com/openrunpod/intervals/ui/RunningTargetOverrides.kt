package com.openrunpod.intervals.ui

import kotlin.math.roundToInt

internal const val RUNNING_SPEED_STEP_KMH = 0.5f
internal const val RUNNING_INCLINE_STEP_PERCENT = 0.5f
internal const val MAX_RUNNING_SPEED_KMH = 30f
internal const val MAX_RUNNING_INCLINE_PERCENT = 30f

private fun runningTargetOverrideText(
    speedKmh: Float,
    inclinePercent: Float,
): String {
    return listOf(
        formatKmh(speedKmh.coerceIn(0f, MAX_RUNNING_SPEED_KMH)),
        formatRunningInclinePercent(inclinePercent.coerceIn(0f, MAX_RUNNING_INCLINE_PERCENT))
    ).joinToString(" · ")
}

private fun formatRunningInclinePercent(inclinePercent: Float): String {
    val safeIncline = inclinePercent.coerceIn(0f, MAX_RUNNING_INCLINE_PERCENT)
    return if (safeIncline % 1f == 0f) {
        "${safeIncline.roundToInt()}%"
    } else {
        String.format(java.util.Locale.US, "%.1f%%", safeIncline)
    }
}

internal fun RoutineBlock.runningTargetOverride(speedDeltaKmh: Float, inclineDeltaPercent: Float): String {
    val nextSpeed = ((graphTargetSpeedKmh() ?: 0f) + speedDeltaKmh).coerceIn(0f, MAX_RUNNING_SPEED_KMH)
    val nextIncline = ((runningInclinePercent() ?: 0f) + inclineDeltaPercent)
        .coerceIn(0f, MAX_RUNNING_INCLINE_PERCENT)
    return runningTargetOverrideText(nextSpeed, nextIncline)
}

internal fun List<RoutineBlock>.withTargetOverrides(overrides: Map<Int, String>): List<RoutineBlock> =
    map { block -> overrides[block.index]?.let { block.copy(targetText = it) } ?: block }
