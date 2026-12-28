package com.openrunpod.data

import com.openrunpod.platform.formatUs

/** A stride covers one cycle of one foot. Estimate step length as half a stride assuming symmetry. */
data class RunningSample(
    val elapsedMs: Long,
    val durationSec: Double,
    val strideLengthM: Double,
    val cadenceSpm: Double,
    val speedMps: Double,
    val groundContactMs: Double? = null,
    val footVerticalM: Double? = null,
    val footVerticalRatioPct: Double? = null,
    val gradePct: Double? = null,
) {
    val stepLengthM: Double get() = strideLengthM / 2.0
    val paceSecPerKm: Double get() = 1000.0 / speedMps

    fun toCsv(): String =
        listOf(
            elapsedMs.toString(),
            durationSec,
            strideLengthM,
            cadenceSpm,
            speedMps,
            groundContactMs,
            footVerticalM,
            footVerticalRatioPct,
            gradePct,
        ).joinToString(",") { if (it is Double) formatUs("%.6f", it) else it?.toString() ?: "" }

    companion object {
        const val FILE = "running_metrics.csv"
        const val HEADER =
            "elapsed_ms,duration_s,stride_length_m,cadence_spm,speed_mps," +
                "estimated_gct_ms,foot_vertical_m,foot_vertical_ratio_pct,grade_pct"
    }
}
