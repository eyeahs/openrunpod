package com.openrunpod.data

import com.openrunpod.ui.localized

import com.openrunpod.platform.formatUs
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import kotlin.math.roundToInt

/** Calendar and workout_doc fields follow the IntervalsGym week and workout import. */
internal fun JSONArray.calendarEntries(planned: Boolean): List<IntervalsCalendarEntry> =
    (0 until length()).mapNotNull { index ->
        val item = optJSONObject(index) ?: return@mapNotNull null
        val id = item.text("id") ?: return@mapNotNull null
        val start = item.optString("start_date_local")
        val date = runCatching { LocalDate.parse(start.take(10)) }.getOrNull() ?: return@mapNotNull null
        val sport = item.text("type") ?: "Workout"
        val isRun = sport in setOf("Run", "TrailRun", "VirtualRun", "Treadmill", "TreadmillRun")
        val document = item.optJSONObject("workout_doc")
        val description = item.text("description") ?: document?.text("description").orEmpty()
        val durationMs = (item.positive("moving_time") ?: item.positive("elapsed_time") ?: item.positive("duration")
            ?: document?.positive("duration"))?.times(1000)?.toLong()
        val distance = item.positive("distance") ?: document?.positive("distance")
        val name = item.text("name") ?: sport
        val steps = if (planned) workoutSteps(document) else emptyList()
        IntervalsCalendarEntry(
            id, date.toString(), start.drop(11).take(5).takeUnless { it == "00:00" }.orEmpty(),
            name, sport, planned, isRun, durationMs, distance,
            if (planned && isRun && steps.isEmpty()) listOf(IntervalsWorkoutStep(name, durationMs, distance.takeIf { durationMs == null })) else steps,
            description, item.text("paired_event_id"),
            trainingLoad = item.optInt("icu_training_load", -1).takeIf { it >= 0 },
            weightLiftedKg = item.positive("kg_lifted") ?: item.positive("weight_lifted") ?: item.positive("weightLifted"),
            externalId = item.text("external_id") ?: item.text("externalId"),
        )
    }

private fun workoutSteps(document: JSONObject?): List<IntervalsWorkoutStep> = buildList {
    val steps = document?.optJSONArray("steps") ?: return@buildList
    val thresholdPace = document.positive("threshold_pace")
    var remainingNodes = 4_000
    fun appendSteps(array: JSONArray, depth: Int, cue: String) {
        if (depth > 8) return
        for (index in 0 until array.length()) {
            val step = array.optJSONObject(index) ?: continue
            val reps = step.optInt("reps", 1).coerceIn(1, 500)
            val nested = step.optJSONArray("steps")
            repeat(reps) { rep ->
                if (size >= 1000 || remainingNodes-- <= 0) return
                val repeatCue = if (reps > 1) localized("${rep + 1}/$reps 반복", "Repeat ${rep + 1}/$reps") else cue
                if (nested != null) {
                    appendSteps(nested, depth + 1, repeatCue)
                } else {
                    val intensity = step.text("intensity").orEmpty().lowercase()
                    val (label, recovery) = when {
                        step.optBoolean("warmup") || intensity == "warmup" -> localized("워밍업", "Warmup") to true
                        step.optBoolean("cooldown") || intensity == "cooldown" -> localized("쿨다운", "Cooldown") to true
                        intensity in setOf("rest", "recovery", "recover") -> localized("회복", "Recovery") to true
                        else -> localized("러닝", "Run") to false
                    }
                    // Distance-based steps may also carry a resolved expected duration.
                    val open = step.optBoolean("until_lap_press")
                    val distance = step.positive("distance").takeUnless { open }
                    val duration = step.positive("duration")?.times(1000)?.toLong().takeUnless { open }
                    val target = buildList {
                        step.runningPaceText(thresholdPace)?.let(::add)
                        (step.target("_grade", "grade") ?: step.target("_incline", "incline"))
                            ?.let { add(localized("경사 $it", "Grade $it")) }
                        listOf("hr", "power", "cadence").mapNotNullTo(this) { key -> step.target("_$key", key) }
                    }.distinct().joinToString(" · ")
                    add(IntervalsWorkoutStep(step.text("text") ?: label, duration, distance, target, recovery, repeatCue))
                }
            }
        }
    }
    appendSteps(steps, 0, "")
}

/**
 * Resolved pace is in m/s. Preserve an authored absolute pace when present and convert in other
 * cases, so a percentage of threshold pace never becomes a running graph's incline.
 */
private fun JSONObject.runningPaceText(thresholdMps: Double?): String? {
    val authored = optJSONObject("pace")
    val resolved = optJSONObject("_pace")
    fun JSONObject.units() = text("units").orEmpty().lowercase().replace(" ", "")
    fun JSONObject.paceText(secondsPerUnit: Double): String? =
        paceRange { raw ->
            val seconds = (raw * secondsPerUnit).roundToInt().coerceAtLeast(1)
            formatUs("%d:%02d", seconds / 60, seconds % 60)
        }?.plus("/km")

    fun JSONObject.absolutePaceText(): String? = when (units()) {
        "secs/km", "secs_km", "s/km" -> paceText(1.0)
        "secs/mi", "secs_mile", "s/mi" -> paceText(1.0 / 1.609344)
        "/km", "min/km", "mins/km", "mins_km" -> paceText(60.0)
        "/mi", "min/mi", "mins/mi", "mins_mile" -> paceText(60.0 / 1.609344)
        "km/h", "kmh", "kph" -> paceRange(::compactNumber)?.plus("km/h")
        "m/s", "mps", "m_s" -> paceRange { compactNumber(it * 3.6) }?.plus("km/h")
        else -> null
    }

    return authored?.absolutePaceText()
        ?: resolved?.absolutePaceText()
        ?: resolved?.takeIf { it.units().isBlank() }?.paceRange { compactNumber(it * 3.6) }?.plus("km/h")
        ?: authored?.takeIf { thresholdMps != null && it.units() in setOf("%pace", "%thresholdpace") }
            ?.paceRange { compactNumber(it * checkNotNull(thresholdMps) * 0.036) }?.plus("km/h")
        ?: target("_pace", "pace")
}

private fun JSONObject.paceRange(format: (Double) -> String): String? {
    val first = positive("start")
    val last = positive("end")
    return if (first != null && last != null && first != last) {
        "${format(first)}–${format(last)}"
    } else {
        (positive("value") ?: first ?: last)?.let(format)
    }
}

private fun compactNumber(value: Double): String =
    formatUs("%.3f", value).trimEnd('0').trimEnd('.')

private fun JSONObject.target(authored: String, resolved: String): String? {
    val original = optJSONObject(resolved)
    val normalized = optJSONObject(authored)
    val contents = normalized?.takeIf { it.text("units") != null } ?: original ?: normalized
        ?: return text(authored) ?: text(resolved)
    val units = contents.text("units").orEmpty()
    val paceSuffix = when (units.lowercase()) {
        "secs/km", "secs_km" -> "/km"
        "secs/mi", "secs_mile" -> "/mi"
        else -> null
    }
    fun number(key: String) = contents.optDouble(key).takeIf { it.isFinite() }?.let {
        when {
            paceSuffix != null && it > 0 -> it.roundToInt().let { seconds -> formatUs("%d:%02d", seconds / 60, seconds % 60) }
            it % 1.0 == 0.0 -> it.toLong().toString()
            else -> formatUs("%.2f", it).trimEnd('0')
        }
    }
    val first = number("start")
    val last = number("end")
    val value = if (first != null && last != null && first != last) "$first–$last" else number("value") ?: first ?: last
    return listOfNotNull(value?.plus(paceSuffix ?: units), contents.text("target")).distinct().joinToString(" ").ifBlank { null }
}

private fun JSONObject.positive(key: String): Double? = optDouble(key).takeIf { it.isFinite() && it > 0 }
private fun JSONObject.text(key: String): String? = if (isNull(key)) null else optString(key).trim().ifBlank { null }
