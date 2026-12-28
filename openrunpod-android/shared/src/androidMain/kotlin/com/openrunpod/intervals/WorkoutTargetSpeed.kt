package com.openrunpod.intervals

private val speed = Regex("""(\d+(?:\.\d+)?)\s*km\s*/\s*h""", RegexOption.IGNORE_CASE)
private val pace = Regex("""(\d{1,2}):([0-5]\d)\s*(?:min\s*)?/\s*km""", RegexOption.IGNORE_CASE)
private val range = Regex("""\d\s*(?:[-–~]|\bto\b)\s*\d""", RegexOption.IGNORE_CASE)

internal fun workoutTargetSpeedMps(target: String): Double? {
    if (range.containsMatchIn(target)) return null
    val speeds = speed.findAll(target).toList()
    val paces = pace.findAll(target).toList()
    if (speeds.size > 1 || paces.size > 1) return null
    val kmh = speeds.singleOrNull()?.groupValues?.get(1)?.toDoubleOrNull()
    val paceSpeed = paces.singleOrNull()?.groupValues?.let { (_, minutes, seconds) ->
        1000.0 / (minutes.toInt() * 60 + seconds.toInt())
    }
    val mps = kmh?.div(3.6) ?: paceSpeed ?: return null
    if (kmh != null && paceSpeed != null && kotlin.math.abs(mps - paceSpeed) > 0.1) return null
    return mps.takeIf { it in 0.0..9.0 }
}
