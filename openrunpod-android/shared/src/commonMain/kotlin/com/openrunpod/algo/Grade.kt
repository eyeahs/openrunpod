package com.openrunpod.algo

import kotlin.math.sqrt

/**
 * Grade estimation.
 * Displacement is relative to the belt plane, so a forward stride on an incline also gains height.
 *   Grade (%) = 100 × total vertical displacement / total horizontal displacement
 * Reduce stride noise by summing over a time window (30 seconds by default).
 */
class GradeWindow(
    private val windowSec: Double = 30.0,
    private val minSec: Double = 8.0,
) {
    private class Item(
        val vert: Double,
        val horiz: Double,
        val time: Double,
    )

    private val items = ArrayDeque<Item>()

    fun add(s: Stride) {
        if (!GradeQuality.usable(s)) return
        items.addLast(Item(s.vertM, s.horizM, s.timeSec))
        // Recompute the sums over a few dozen strides to avoid accumulating rounding errors on long runs.
        var t = items.sumOf { it.time }
        while (items.size > 1 && t - items.first().time >= windowSec) t -= items.removeFirst().time
    }

    fun clear() = items.clear()

    private val time: Double get() = items.sumOf { it.time }

    /** Estimated grade in percent, or null with less than minSec of data. */
    val rawPct: Double? get() {
        val h = items.sumOf { it.horiz }
        return if (time < minSec || h <= 0) null else items.sumOf { it.vert } / h * 100
    }

    /** Standard error of the window mean in percentage points, estimated from stride variability. */
    val sePct: Double? get() {
        val n = items.size
        val h = items.sumOf { it.horiz }
        if (n < 5 || h <= 0) return null
        val r = items.sumOf { it.vert } / h
        return sqrt(
            items.sumOf {
                val e = it.vert - r * it.horiz
                e * e
            } / (n - 1) / n,
        ) / (h / n) * 100
    }

}

object GradeQuality {
    /** Exclude saturated strides because clipped acceleration distorts the integral. */
    const val MAX_SAT_FRAC = 0.01

    fun usable(s: Stride) = s.satFrac <= MAX_SAT_FRAC && s.horizM > 0.1
}
