package com.openrunpod.intervals.ui

import com.openrunpod.data.IntervalsCalendarEntry
import com.openrunpod.data.IntervalsRunResult
import com.openrunpod.data.IntervalsWeek
import com.openrunpod.data.STAIR_STEPPER
import java.util.Locale
import kotlin.math.abs

internal data class WeeklyTrainingRow(
    val entry: IntervalsCalendarEntry,
    val plan: IntervalsCalendarEntry? = null,
    val localResult: IntervalsRunResult? = null,
) {
    val graphWorkout get() = plan ?: entry
}

internal fun IntervalsWeek.trainingRows(saved: List<IntervalsRunResult>): List<WeeklyTrainingRow> {
    val plans = entries.filter { it.planned }
    val activities = entries.filterNot { it.planned }
    val externalIds = activities.mapNotNull { it.externalId }.toSet()
    val results = activities.map(::WeeklyTrainingRow) + saved.mapNotNull { result ->
        if (!result.canUpload || result.date !in from..through || "openrunpod-interval-${result.id}" in externalIds) return@mapNotNull null
        val entry = IntervalsCalendarEntry(
            result.id, result.date, "", result.name, result.sport, false, result.sport != STAIR_STEPPER,
            result.elapsedMs, result.distanceM.takeUnless { result.sport == STAIR_STEPPER },
            pairedEventId = result.workoutId.takeIf(String::isNotBlank),
        )
        WeeklyTrainingRow(entry, localResult = result)
    }

    val unused = plans.toMutableList()
    // Reserve a plan for its explicitly linked result before matching other activities by sport and date.
    val confirmed = results.map { row ->
        val plan = unused.firstOrNull { it.id == row.entry.pairedEventId } ?: return@map row
        unused.remove(plan)
        row.copy(plan = plan)
    }
    val paired = confirmed.map { row ->
        if (row.plan != null || row.entry.pairedEventId != null) return@map row
        val result = row.entry
        val match = unused.filter { plan -> plan.matches(result) }.maxByOrNull { it.matchScore(result) } ?: return@map row
        unused.remove(match)
        row.copy(plan = match)
    }
    return (paired + unused.map(::WeeklyTrainingRow)).sortedWith(compareBy(
        { it.entry.date }, { it.entry.time }, { !it.entry.planned }, { it.entry.name },
    ))
}

private fun IntervalsCalendarEntry.matches(result: IntervalsCalendarEntry): Boolean {
    val type = graphSportType()
    return date == result.date && type == result.graphSportType() &&
        (type != TrainingSportType.OTHER || normalizedName() == result.normalizedName())
}

private fun IntervalsCalendarEntry.matchScore(result: IntervalsCalendarEntry): Int {
    val nameScore = if (normalizedName() == result.normalizedName()) 30 else 0
    val strengthScore = if (graphSportType() == TrainingSportType.STRENGTH) 20 else 0
    val durationScore = if (durationMs != null && result.durationMs != null) {
        when (abs(durationMs - result.durationMs)) {
            in 0L..60_000L -> 12
            in 60_001L..300_000L -> 6
            else -> 0
        }
    } else 0
    val distanceScore = if (distanceM != null && result.distanceM != null) {
        when (abs(distanceM - result.distanceM)) {
            in 0.0..50.0 -> 12
            in 50.0..500.0 -> 6
            else -> 0
        }
    } else 0
    return nameScore + strengthScore + durationScore + distanceScore
}

private fun IntervalsCalendarEntry.normalizedName(): String =
    name.ifBlank { sport }.lowercase(Locale.KOREAN).replace(" ", "").replace("_", "").replace("-", "")
