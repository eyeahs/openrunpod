package com.openrunpod.algo

import com.openrunpod.protocol.PodProtocol
import kotlin.math.min
import kotlin.math.sqrt

/** Estimates single-foot cycles from repeating gyroscope waveforms when ZUPT cannot resolve a stride. */
internal class ImuCadenceEstimator {
    private val segments = mutableListOf<List<Vec3>>()
    private var bins = mutableListOf<Vec3>()
    private var binTime = 0.0
    private var rotation = Vec3.ZERO

    fun push(gyroLsb: Vec3, dt: Double) {
        var remaining = dt
        while (remaining > 1e-9) {
            val span = min(remaining, BIN_SECONDS - binTime)
            rotation += gyroLsb * span
            binTime += span
            remaining -= span
            if (binTime >= BIN_SECONDS - 1e-9) {
                bins += rotation * (1.0 / binTime)
                binTime = 0.0
                rotation = Vec3.ZERO
            }
        }
    }

    fun interrupt() {
        if (bins.size >= MIN_BINS) segments += bins
        bins = mutableListOf()
        binTime = 0.0
        rotation = Vec3.ZERO
    }

    fun estimateRpm(): Double? {
        interrupt()
        val movingSegments = segments.mapNotNull { segment ->
            val mean = segment.reduce(Vec3::plus) * (1.0 / segment.size)
            val centered = segment.map { it - mean }
            val rmsDps = sqrt(centered.sumOf { it.dot(it) } / centered.size) * PodProtocol.GYRO_DPS_PER_LSB
            centered.takeIf { rmsDps >= 20.0 }
        }
        if (movingSegments.isEmpty()) return null

        val scores = DoubleArray(MAX_LAG + 2)
        for (lag in (MIN_LAG - 1)..(MAX_LAG + 1)) {
            var similarity = 0.0
            var firstEnergy = 0.0
            var secondEnergy = 0.0
            for (segment in movingSegments) {
                for (index in 0 until segment.size - lag) {
                    val first = segment[index]
                    val second = segment[index + lag]
                    similarity += first.dot(second)
                    firstEnergy += first.dot(first)
                    secondEnergy += second.dot(second)
                }
            }
            val normalization = sqrt(firstEnergy * secondEnergy)
            if (normalization > 0) scores[lag] = similarity / normalization
        }

        val peaks = (MIN_LAG..MAX_LAG).filter { scores[it] > scores[it - 1] && scores[it] >= scores[it + 1] }
        val best = peaks.maxOfOrNull { scores[it] } ?: return null
        // Longer multiples can match a repeating waveform just as well as one foot cycle.
        val lag = peaks.firstOrNull { scores[it] >= maxOf(0.55, 0.90 * best) } ?: return null
        val before = scores[lag - 1]
        val after = scores[lag + 1]
        val offset = (after - before) / (2 * (2 * scores[lag] - before - after))
        return 60.0 / ((lag + offset) * BIN_SECONDS)
    }

    private companion object {
        const val BIN_SECONDS = 0.02
        const val MIN_BINS = 200
        const val MIN_LAG = 22
        const val MAX_LAG = 80
    }
}
