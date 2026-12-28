package com.openrunpod.data

internal const val STAIR_STEPPER = "StairStepper"

data class IntervalsWorkoutStep(
    val title: String,
    val durationMs: Long? = null,
    val distanceM: Double? = null,
    val target: String = "",
    val recovery: Boolean = false,
    val cue: String = "",
)

data class IntervalsCalendarEntry(
    val id: String,
    val date: String,
    val time: String,
    val name: String,
    val sport: String,
    val planned: Boolean,
    val isRun: Boolean,
    val durationMs: Long?,
    val distanceM: Double?,
    val steps: List<IntervalsWorkoutStep> = emptyList(),
    val description: String = "",
    val pairedEventId: String? = null,
    val trainingLoad: Int? = null,
    val weightLiftedKg: Double? = null,
    val externalId: String? = null,
    val localInterval: Boolean = false,
)

data class IntervalsWeek(
    val from: String = "",
    val through: String = "",
    val entries: List<IntervalsCalendarEntry> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
)

data class IntervalsRunProgress(
    val workout: IntervalsCalendarEntry,
    val stepIndex: Int,
    val elapsedMs: Long,
    val stepElapsedMs: Long,
    val distanceM: Double,
    val stepDistanceM: Double,
    val paused: Boolean,
    val speedMps: Double?,
    val gradePct: Double?,
    val heartRate: Int?,
    val cadenceRpm: Double?,
    val runId: String = "",
    val warmupElapsedMs: Long? = null,
    val heartRateSamples: List<IntervalsHeartRateSample> = emptyList(),
    val latestStepHeightM: Double? = null,
    val stairCadenceSpm: Double? = null,
    val stairMotionTitle: String? = null,
    val treadmillSettingGradePct: Double? = null,
    val ascentM: Double? = null,
    val descentM: Double? = null,
    val climbedSteps: Int? = null,
    val descendedSteps: Int? = null,
    val stepmillHeightM: Double? = null,
    val targetOverrides: Map<Int, String> = emptyMap(),
    val n27aMps: Double? = null,
)

data class IntervalsHeartRateSample(val timestampMs: Long, val bpm: Int)

data class IntervalsRunResult(
    val id: String,
    val workoutId: String,
    val name: String,
    val date: String,
    val elapsedMs: Long,
    val distanceM: Double,
    val uploaded: Boolean,
    val canUpload: Boolean = false,
    val averageSpeedMps: Double? = null,
    val averageGradePct: Double? = null,
    val averageCadenceRpm: Double? = null,
    val laps: List<IntervalsLapResult> = emptyList(),
    val sport: String = "Run",
    val ascentM: Double? = null,
    val descentM: Double? = null,
    val climbedSteps: Int? = null,
    val descendedSteps: Int? = null,
    val stepmillHeightM: Double? = null,
)

data class WorkoutBlockLap(
    val label: String,
    val startSecond: Int,
    val endSecond: Int,
    val recovery: Boolean,
)

data class IntervalsLapResult(
    val title: String,
    val elapsedMs: Long,
    val distanceM: Double,
    val averageSpeedMps: Double?,
    val averageGradePct: Double?,
    val averageCadenceRpm: Double?,
)

data class IntervalsRunCompletion(
    val id: String,
    val workout: IntervalsCalendarEntry,
    val elapsedMs: Long,
    val uploaded: Boolean = false,
    val awaitingSaveChoice: Boolean = false,
    val error: String? = null,
    val targetOverrides: Map<Int, String> = emptyMap(),
)

data class IntervalsRunState(
    val progress: IntervalsRunProgress? = null,
    val completion: IntervalsRunCompletion? = null,
    val results: List<IntervalsRunResult> = emptyList(),
    val busy: Boolean = false,
    val retrySave: Boolean = false,
    val message: String? = null,
)
