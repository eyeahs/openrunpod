package com.openrunpod.intervals

import com.openrunpod.data.IntervalsWorkoutStep
import com.openrunpod.ui.localized
import com.openrunpod.platform.formatUs
import kotlin.math.roundToInt

internal data class LocalIntervals(
    val speedKmh: Double,
    val workSeconds: Int,
    val restSeconds: Int,
    val repeats: Int,
    val warmupSeconds: Int,
    val cooldownSeconds: Int,
    val treadmillGradePct: Double = 0.0,
) {
    val valid: Boolean
        get() = speedKmh in 1.0..32.4 && workSeconds in 1..MAX_PHASE_SECONDS &&
            restSeconds in 0..MAX_PHASE_SECONDS && repeats in 1..100 &&
            warmupSeconds in 0..MAX_PHASE_SECONDS && cooldownSeconds in 0..MAX_PHASE_SECONDS &&
            treadmillGradePct in LOCAL_TREADMILL_GRADE_RANGE &&
            workSeconds.toLong() * repeats + restSeconds.toLong() * (repeats - 1) + warmupSeconds + cooldownSeconds <= 86_400

    fun steps(): List<IntervalsWorkoutStep> {
        require(valid)
        return buildList {
            if (warmupSeconds > 0) add(IntervalsWorkoutStep("웜업", warmupSeconds * 1000L))
            repeat(repeats) { index ->
                add(IntervalsWorkoutStep(
                    "인터벌 ${index + 1}/$repeats",
                    workSeconds * 1000L,
                    target = formatUs("%.6f", speedKmh).trimEnd('0').trimEnd('.') + " km/h",
                ))
                if (index < repeats - 1 && restSeconds > 0) {
                    add(IntervalsWorkoutStep("휴식", restSeconds * 1000L, recovery = true))
                }
            }
            if (cooldownSeconds > 0) add(IntervalsWorkoutStep("쿨다운", cooldownSeconds * 1000L))
        }
    }
}

internal enum class LocalIntervalPreset(val repeats: Int, val minutes: Int) {
    ThreeByTen(3, 10), FiveBySix(5, 6), TenByThree(10, 3);

    val key get() = "${repeats}x${minutes}m"
}

internal val LOCAL_TREADMILL_GRADE_RANGE = -30.0..30.0

private const val MAX_PHASE_SECONDS = 10_800

internal fun intervalTimeSeconds(value: String): Int? {
    val parts = value.trim().split(':')
    val minutes = parts.firstOrNull()?.toIntOrNull()?.takeIf { it in 0..180 } ?: return null
    val seconds = when (parts.size) {
        1 -> 0
        2 -> parts[1].takeIf { it.length == 2 }?.toIntOrNull()?.takeIf { it in 0..59 } ?: return null
        else -> return null
    }
    return (minutes * 60 + seconds).takeIf { it <= MAX_PHASE_SECONDS }
}

internal fun intervalClock(seconds: Int): String =
    "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"

internal fun intervalPace(speedKmh: Double): String =
    intervalClock((3600 / speedKmh).roundToInt())

/** Translate generated labels at display time, including labels from older saved workouts. */
internal fun workoutDisplayName(name: String): String = when (name) {
    "웜업" -> localized(name, "Warm-up")
    "휴식" -> localized(name, "Rest")
    "쿨다운" -> localized(name, "Cool-down")
    "계단 활동" -> localized(name, "Stairs")
    "스텝밀" -> localized(name, "Stepmill")
    else -> if (name.startsWith("인터벌 ")) localized(name, "Interval " + name.removePrefix("인터벌 ")) else name
}
