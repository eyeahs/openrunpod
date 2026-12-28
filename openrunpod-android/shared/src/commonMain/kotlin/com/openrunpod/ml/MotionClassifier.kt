package com.openrunpod.ml

import com.openrunpod.ui.localized

internal enum class MotionLabel(
    private val ko: String, private val en: String,
    val referenceGradePct: Int? = null,
    val recordable: Boolean = true,
) {
    Running("러닝", "Running", recordable = false),
    Stationary("정지", "Stationary", recordable = false),
    Walking("평지 걷기 신호", "Level walking", referenceGradePct = 0),
    Other("러닝 아님", "Other"),
    StairsUp("계단 오르기", "Upstairs"),
    StairsDown("계단 내리기", "Downstairs");

    val title get() = localized(ko, en)
}

internal const val MOTION_WINDOWS_PER_LABEL = 300

/** Reject confidently detected non-locomotion before comparing locomotion types. */
internal class MotionClassifier private constructor(
    private val gate: Neighbors?,
    private val locomotion: Neighbors,
) {
    val usesTemporalFeatures get() = locomotion.width == MOTION_FEATURE_COUNT

    fun classify(features: DoubleArray): MotionLabel? {
        gate?.let {
            val scores = it.scores(features)
            val handling = scores.getValue(MotionLabel.Other)
            val movement = scores.filterKeys { label -> label != MotionLabel.Other }.values.min()
            if (handling < 0.60 * movement && handling / it.width <= 0.8) return MotionLabel.Other
        }
        val ranked = locomotion.scores(features).entries.sortedBy { it.value }
        val best = ranked.first()
        val next = ranked.getOrNull(1)
        if (best.value / locomotion.width > 2.0 || next != null && best.value >= 0.85 * next.value) return null
        return best.key
    }

    private class Neighbors(raw: Map<MotionLabel, List<DoubleArray>>, val width: Int) {
        private val scaling: FeatureStandardization
        private val examples: Map<MotionLabel, List<DoubleArray>>

        init {
            // Sample equally from each class when estimating feature scales.
            val count = raw.values.minOf { it.size }
            val groups = raw.mapValues { (_, rows) -> rows.map { it.copyOf(width) } }
            val balanced = groups.values.flatMap { rows -> List(count) { rows[it * rows.size / count] } }
            scaling = FeatureStandardization.fit(balanced)
            examples = groups.mapValues { (_, rows) -> rows.map { scaling.normalizeClipped(it, 4.0) } }
        }

        fun scores(features: DoubleArray): Map<MotionLabel, Double> {
            val input = scaling.normalizeClipped(features, 4.0)
            return examples.mapValues { (_, rows) ->
                var first = Double.POSITIVE_INFINITY
                var second = first
                var third = first
                for (row in rows) {
                    var distance = 0.0
                    for (i in input.indices) {
                        val difference = input[i] - row[i]
                        distance += difference * difference
                    }
                    when {
                        distance < first -> { third = second; second = first; first = distance }
                        distance < second -> { third = second; second = distance }
                        distance < third -> third = distance
                    }
                }
                when (rows.size) {
                    1 -> first
                    2 -> (first + second) / 2
                    else -> (first + second + third) / 3
                }
            }
        }
    }

    companion object {
        fun fit(running: List<DoubleArray>, other: Map<MotionLabel, List<DoubleArray>>): MotionClassifier? {
            if (running.isEmpty()) return null
            val examples = other.filterKeys { it.recordable }.filterValues { it.isNotEmpty() }
            if (examples.isEmpty()) return null
            val labeled = examples + (MotionLabel.Running to running)
            val movement = labeled.filterKeys { it != MotionLabel.Other }
            val width = if (movement.values.all { rows -> rows.any { it.size == MOTION_FEATURE_COUNT } }) {
                MOTION_FEATURE_COUNT
            } else movement.values.minOf { rows -> rows.minOf { it.size } }
            val usable = movement.mapValues { (_, rows) -> rows.filter { it.size >= width } }
            // Gate and locomotion stages are fitted separately. Legacy handling records still train the gate.
            val gateWidth = minOf(RAW_FEATURE_COUNT, labeled.values.minOf { rows -> rows.minOf { it.size } })
            val gate = if (MotionLabel.Other in labeled) Neighbors(labeled, gateWidth) else null
            return MotionClassifier(gate, Neighbors(usable, width))
        }
    }
}
