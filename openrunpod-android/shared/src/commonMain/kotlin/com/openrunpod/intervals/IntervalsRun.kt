package com.openrunpod.intervals

import com.openrunpod.ui.localized
import com.openrunpod.algo.StairElevation
import com.openrunpod.data.IntervalsCalendarEntry
import com.openrunpod.data.IntervalsRunProgress
import kotlin.math.roundToLong

internal data class RunReading(
    val speedMps: Double? = null,
    val gradePct: Double? = null,
    val cadenceRpm: Double? = null,
    val heartRate: Int? = null,
    val stairDirection: Int? = null,
    val n27aMps: Double? = null,
)

internal data class RunPoint(
    val elapsedMs: Long,
    val distanceM: Double,
    val reading: RunReading,
)

internal data class RunLap(
    val stepIndex: Int,
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val distanceM: Double,
    val recovery: Boolean,
)

internal class IntervalsRun(
    val id: String,
    val athleteId: String,
    val workout: IntervalsCalendarEntry,
    startedAtMs: Long,
    nowMs: Long,
    warmingUp: Boolean = false,
) {
    private var startedAtMs = startedAtMs
    private var warmupElapsedMs: Long? = if (warmingUp) 0L else null
    private var lastUpdateMs = nowMs
    private var lastReading = RunReading()
    private var elapsedMs = 0L
    private var distanceM = 0.0
    private var stepStartMs = 0L
    private var stepStartM = 0.0
    private var stepIndex = 0
    private var paused = false
    private val points = mutableListOf<RunPoint>()
    private val laps = mutableListOf<RunLap>()
    val finished get() = stepIndex == workout.steps.size
    val warmingUp get() = warmupElapsedMs != null
    val currentStepIndex get() = stepIndex
    val durationMs get() = elapsedMs

    fun advance(nowMs: Long, reading: RunReading) {
        val delta = (nowMs - lastUpdateMs).coerceAtLeast(0)
        lastUpdateMs = nowMs
        if (paused || finished) return
        if (warmingUp) {
            warmupElapsedMs = checkNotNull(warmupElapsedMs) + delta
            lastReading = reading
            return
        }
        // Limit distance during scheduling stalls. No speed is inferred from the workout targets.
        val measuredMs = delta.coerceAtMost(MAX_READING_HOLD_MS)
        consume(measuredMs, lastReading)
        consume((delta - measuredMs).coerceAtMost(MAX_RUN_MS), RunReading())
        lastReading = reading
    }

    fun beginBlocks(nowMs: Long, startedAtMs: Long, reading: RunReading) {
        if (!warmingUp) return
        this.startedAtMs = startedAtMs
        lastUpdateMs = nowMs
        lastReading = reading
        warmupElapsedMs = null
    }

    fun previous() {
        if (!warmingUp && !finished && stepIndex > 0) openStep(stepIndex - 1)
    }

    fun togglePause() {
        paused = !paused
        lastReading = RunReading()
    }

    fun next() {
        if (!warmingUp && !finished) openStep(stepIndex + 1)
    }

    private fun openStep(index: Int) {
        if (elapsedMs > stepStartMs) {
            val step = workout.steps[stepIndex]
            laps += RunLap(stepIndex, step.title, stepStartMs, elapsedMs, distanceM - stepStartM, step.recovery)
        }
        stepIndex = index
        stepStartMs = elapsedMs
        stepStartM = distanceM
    }

    fun progress() = IntervalsRunProgress(
        workout, stepIndex, elapsedMs, elapsedMs - stepStartMs, distanceM, distanceM - stepStartM, paused,
        lastReading.speedMps, lastReading.gradePct, lastReading.heartRate, lastReading.cadenceRpm,
        runId = id, warmupElapsedMs = warmupElapsedMs, n27aMps = lastReading.n27aMps,
    )

    fun finish(): RecordedIntervalsRun {
        if (!finished && elapsedMs > stepStartMs) next()
        require(elapsedMs >= 1_000) { localized("1초 이상 수행한 운동을 저장할 수 있습니다.", "Record at least one second before saving.") }
        return RecordedIntervalsRun(id, athleteId, workout, startedAtMs, elapsedMs, distanceM, laps.toList(), points.toList())
    }

    private fun consume(durationMs: Long, reading: RunReading) {
        var remainingMs = durationMs
        val mps = reading.speedMps ?: 0.0
        while (remainingMs > 0 && !finished && elapsedMs < MAX_RUN_MS) {
            val step = workout.steps[stepIndex]
            val untilBoundary = when {
                step.distanceM != null && mps > 0 -> ((step.distanceM - (distanceM - stepStartM)) / mps * 1000).roundToLong()
                step.distanceM == null && step.durationMs != null -> step.durationMs - (elapsedMs - stepStartMs)
                else -> Long.MAX_VALUE
            }.coerceAtLeast(1)
            val amount = minOf(remainingMs, untilBoundary, MAX_RUN_MS - elapsedMs)
            elapsedMs += amount
            distanceM += mps * amount / 1000.0
            val point = RunPoint(elapsedMs, distanceM, reading)
            if (points.lastOrNull()?.elapsedMs?.div(1000) == elapsedMs / 1000) {
                points[points.lastIndex] = point
            } else {
                points += point
            }
            remainingMs -= amount
            if (amount == untilBoundary) next()
        }
        if (elapsedMs == MAX_RUN_MS) while (!finished) next()
    }

    private companion object {
        const val MAX_READING_HOLD_MS = 750L
        const val MAX_RUN_MS = 24 * 60 * 60 * 1000L
    }
}

internal data class RecordedIntervalsRun(
    val id: String,
    val athleteId: String,
    val workout: IntervalsCalendarEntry,
    val startedAtMs: Long,
    val elapsedMs: Long,
    val distanceM: Double,
    val laps: List<RunLap>,
    val points: List<RunPoint>,
    val elevation: StairElevation? = null,
)
