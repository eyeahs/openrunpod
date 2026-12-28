package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import java.io.File
import kotlin.math.abs

internal const val WORKOUT_TARGETS = "workout_targets.csv"
internal const val WORKOUT_TRAINING_APPROVAL = "use_workout_targets"

internal class WorkoutSpeedReference(dir: File) {
    private data class Target(val at: Long, val mps: Double?)
    private val excluded = WorkoutBlockExclusions.read(dir)
    private val targets = File(dir, WORKOUT_TARGETS).useLines { lines ->
        lines.map { line ->
            Target(line.substringBefore(',').toLong().coerceAtLeast(0), line.substringAfter(',').toDoubleOrNull()?.takeIf { it in 0.0..9.0 })
        }.toList().groupBy { it.at }.values.map { it.last() }.sortedBy { it.at }.let {
            if (it.firstOrNull()?.at?.let { first -> first > 0 } == true) listOf(Target(0, null)) + it else it
        }
    }

    init {
        require(excluded.all { start -> targets.any { it.at == start } }) { localized("학습 제외 블록 정보를 확인할 수 없습니다.", "Could not verify excluded workout blocks.") }
    }

    val lastTargetMs get() = targets.lastOrNull()?.at ?: 0L

    fun blockStartMs(index: Int) = targets[index].at

    fun blocks(durationMs: Long): List<ActivityTargetBlock> = targets.mapIndexedNotNull { index, target ->
        val end = minOf(targets.getOrNull(index + 1)?.at ?: durationMs, durationMs)
        val start = target.at.coerceAtLeast(0)
        if (end <= start) null else ActivityTargetBlock(start, end, target.mps?.times(3.6), target.at in excluded)
    }

    fun speed(start: Double, end: Double): Double? = stableTarget(start, end)?.second

    fun stableTarget(
        start: Double,
        end: Double,
        minimumSettlingMs: Double = 0.0,
        endTrimMs: Double = 2_000.0,
        minimumSpeedMps: Double = 6.5 / 3.6,
    ): Pair<Int, Double>? {
        val index = targets.binarySearchBy(start) { it.at.toDouble() }
        val current = if (index >= 0) index else -index - 2
        val target = targets.getOrNull(current) ?: return null
        if (target.at in excluded) return null
        val mps = target.mps?.takeIf { it > minimumSpeedMps } ?: return null
        val previous = targets.getOrNull(current - 1)?.mps
        val settlingMs = if (previous == null) 12_000.0 else 8_000 + abs(mps - previous) * 7200
        val next = targets.getOrNull(current + 1)
        return (current to mps).takeIf { start >= target.at + maxOf(settlingMs, minimumSettlingMs) && (next == null || end <= next.at - endTrimMs) }
    }
}
