package com.openrunpod.intervals.ui

import com.openrunpod.ui.localized
import com.openrunpod.data.IntervalsCalendarEntry
import com.openrunpod.data.IntervalsWorkoutStep
import java.util.Locale

internal enum class RunningSessionPhase { WARMUP, BLOCK, FINISHED }

internal data class HeartRateSample(val timestampMillis: Long, val bpm: Int)

internal const val HEART_RATE_GRAPH_WINDOW_MILLIS = 5 * 60 * 1000L

internal fun formatDuration(seconds: Int): String {
    if (seconds <= 0) return localized("0분", "0 min")
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    return if (hours > 0) localized("${hours}시간 ${minutes}분", "${hours} h ${minutes} min") else localized("${minutes}분", "${minutes} min")
}

internal fun formatClock(seconds: Int): String {
    val safeSeconds = seconds.coerceAtLeast(0)
    val hours = safeSeconds / 3600
    val minutes = (safeSeconds % 3600) / 60
    val secs = safeSeconds % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, secs)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, secs)
    }
}

internal fun formatGraphTime(seconds: Int): String {
    val safeSeconds = seconds.coerceAtLeast(0)
    val hours = safeSeconds / 3600
    val minutes = (safeSeconds % 3600) / 60
    val secs = safeSeconds % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d", hours, minutes)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, secs)
    }
}

internal fun RoutineBlock.runningRepeatProgressText(): String? {
    val iteration = repeatIteration ?: return null
    val count = repeatCount ?: return null
    if (count <= 1 || iteration !in 1..count) return null
    return localized("반복 $iteration / $count", "Repeat $iteration / $count")
}

/** Adapts the calendar's actual step lengths to the IntervalsGym graph and block renderer. */
private fun List<IntervalsWorkoutStep>.toRoutineBlocks(): List<RoutineBlock> {
    var start = 0
    return mapIndexed { index, step ->
        val seconds = ((step.durationMs ?: 1_000) / 1_000).coerceIn(1, 86_400).toInt()
        val repeat = repeatCue.find(step.cue)
        RoutineBlock(
            index = index,
            title = step.title,
            kind = if (step.recovery) "recovery" else "work",
            targetText = step.target,
            durationSeconds = seconds,
            startSecond = start,
            endSecond = start + seconds,
            isRecovery = step.recovery,
            repeatIteration = repeat?.groupValues?.get(1)?.toIntOrNull(),
            repeatCount = repeat?.groupValues?.get(2)?.toIntOrNull(),
        ).also { start = it.endSecond }
    }
}

internal fun IntervalsCalendarEntry.graphSportType(): TrainingSportType = when {
    isRun -> TrainingSportType.RUNNING
    sport in setOf("Ride", "VirtualRide", "MountainBikeRide", "GravelRide", "EBikeRide", "EMountainBikeRide", "Handcycle", "Velomobile") -> TrainingSportType.CYCLING
    sport in setOf("WeightTraining", "Workout", "Crossfit") -> TrainingSportType.STRENGTH
    else -> TrainingSportType.OTHER
}

internal fun IntervalsCalendarEntry.workoutGraphBlocks(): List<RoutineBlock> {
    val blocks = steps.toRoutineBlocks()
    return when (graphSportType()) {
        TrainingSportType.RUNNING -> blocks.withRunningGraphContext(description, name)
        TrainingSportType.CYCLING -> blocks.withCyclingGraphContext(description)
        else -> emptyList()
    }
}

private val repeatCue = Regex("""(\d+)/(\d+)""")
