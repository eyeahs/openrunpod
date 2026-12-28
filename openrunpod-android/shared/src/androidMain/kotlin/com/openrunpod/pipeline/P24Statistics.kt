package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

/** Fit the fixed Ridge readout and initialize the detector from approved windows only. */
internal object P24Statistics {
    fun pairs(rows: List<PhoneTrainingData.Row>): Map<PhoneTrainingData.Row, FloatArray> {
        val random = Random(42)
        val positive = mutableMapOf<PhoneTrainingData.Row, FloatArray>()
        for (group in rows.groupBy { it.day }.values) {
            for (row in group) {
                val candidates = group.filter { abs(it.speed - row.speed) >= 1f }
                if (candidates.isEmpty()) continue
                val other = candidates.random(random)
                positive[row] = FloatArray(18) { abs(row.p05.first[it] - other.p05.last[it]) }
            }
        }
        return positive
    }

    fun normalizeDetector(pairs: Map<PhoneTrainingData.Row, FloatArray>, stats: FloatArray, offsets: JSONObject) {
        val samples = pairs.keys.map { it.p05.support.copyOfRange(2, 20) } + pairs.values
        P05Statistics.normalize("detector.0", 18, samples.asSequence(), stats, offsets)
    }

    fun write(
        rows: List<PhoneTrainingData.Row>,
        pairs: Map<PhoneTrainingData.Row, FloatArray>,
        stats: FloatArray,
        offsets: JSONObject,
    ) {
        val original = rows.filter { it.p05.support[0] == 1f }
        require(original.isNotEmpty()) { localized("P24 학습에 원래 검출기가 확인한 두 주기 이상이 필요합니다.", "P24 requires two cycles from the primary detector.") }
        P05Statistics.write(rows.map { it.p05 }, stats, offsets)
        if (pairs.isNotEmpty()) normalizeDetector(pairs, stats, offsets)
        val size = P05Features.CYCLE_SIZE
        val pooled = original.map { row ->
            val cycles = row.p05.cycles
            val count = row.p05.quality[0].toInt()
            val total = (0 until count).sumOf { cycles[it * size + 1].toDouble() }
            FloatArray(size) { column ->
                (0 until count).sumOf { i ->
                    cycles[i * size + column].toDouble() * cycles[i * size + 1]
                }.div(total).toFloat()
            }
        }
        P05Statistics.normalize("ridge.normalize", size, pooled.asSequence(), stats, offsets)
        val mean = offsets.getInt("ridge.normalize.mean")
        val scale = offsets.getInt("ridge.normalize.scale")
        val active = offsets.getInt("ridge.normalize.active")
        val counts = rows.groupingBy { it.speed }.eachCount()
        val weightMean = rows.map { 1 / sqrt(counts.getValue(it.speed).toDouble()) }.average()
        val system = Array(size + 1) { DoubleArray(size + 2) }
        for (i in 0 until size) system[i][i] = 10.0
        for ((index, row) in original.withIndex()) {
            val weight = 1 / sqrt(counts.getValue(row.speed).toDouble()) / weightMean
            val values = pooled[index]
            val x = DoubleArray(size + 1) { i ->
                if (i == size) 1.0 else
                    ((values[i] - stats[mean + i]) / stats[scale + i]).coerceIn(-6f, 6f).toDouble() * stats[active + i]
            }
            val speed = values[2].toDouble()
            val target = row.speed - speed
            for (i in x.indices) {
                for (j in x.indices) system[i][j] += weight * x[i] * x[j]
                system[i][size + 1] += weight * x[i] * target
            }
        }
        val offset = offsets.getInt("ridge.coefficient")
        for (i in system.indices) {
            val pivot = system[i][i]
            check(pivot > 0)
            for (j in i..size + 1) system[i][j] /= pivot
            for (row in system.indices) {
                if (row == i) continue
                val factor = system[row][i]
                for (j in i..size + 1) system[row][j] -= factor * system[i][j]
            }
        }
        for (i in system.indices) stats[offset + i] = system[i][size + 1].toFloat()
    }
}
