package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import org.json.JSONObject
import kotlin.math.sqrt

/** Populate the full-retraining normalization buffers using approved training windows only. */
internal object P05Statistics {
    fun normalize(prefix: String, count: Int, values: Sequence<FloatArray>, stats: FloatArray, offsets: JSONObject) {
        val sums = DoubleArray(count)
        val squares = DoubleArray(count)
        var n = 0
        for (sample in values) {
            require(sample.size == count)
            for (i in sample.indices) {
                val value = sample[i].toDouble()
                sums[i] += value
                squares[i] += value * value
            }
            n++
        }
        require(n > 0)
        val mean = offsets.getInt("$prefix.mean")
        val scale = offsets.getInt("$prefix.scale")
        val active = offsets.getInt("$prefix.active")
        for (i in sums.indices) {
            val average = sums[i] / n
            val sd = sqrt((squares[i] / n - average * average).coerceAtLeast(0.0))
            stats[mean + i] = average.toFloat()
            stats[scale + i] = sd.coerceAtLeast(1e-5).toFloat()
            stats[active + i] = if (sd >= 1e-5) 1f else 0f
        }
    }

    fun write(rows: List<P05Features>, stats: FloatArray, offsets: JSONObject) {
        val valid = rows.filter { it.support[0] == 1f && it.quality[0] >= 2 }
        require(valid.isNotEmpty()) { localized("P24 학습에 유효한 두 주기 이상의 기록이 필요합니다.", "P24 training requires at least two valid cycles.") }
        val cycles = valid.asSequence().flatMap { row ->
            (0 until row.quality[0].toInt()).asSequence().map {
                val first = it * P05Features.CYCLE_SIZE
                row.cycles.copyOfRange(first, first + P05Features.CYCLE_SIZE)
            }
        }
        normalize("tcn.normalize", P05Features.CYCLE_SIZE, cycles, stats, offsets)
        normalize("gate.normalize", P05Features.QUALITY_SIZE, valid.asSequence().map { it.quality }, stats, offsets)
        normalize("context_norm", P05Features.CONTEXT_SIZE, rows.asSequence().map { it.context }, stats, offsets)
    }
}
