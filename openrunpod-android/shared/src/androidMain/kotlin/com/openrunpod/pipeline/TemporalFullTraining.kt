package com.openrunpod.pipeline

import com.openrunpod.data.SessionStore
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import kotlin.math.sqrt

/** Builds a fresh ORPCNN01 ensemble using the same backpropagation as fine-tuning. */
internal object TemporalFullTraining {
    const val DEFAULT_EPOCHS = 35

    fun train(
        store: SessionStore,
        epochs: Int = DEFAULT_EPOCHS,
        excludedDates: Set<String> = emptySet(),
        check: () -> Unit,
    ): ByteArray {
        val examples = TemporalRetraining.examples(store, excludedDates, 24, 480, check)
        val scales = scales(examples, check)
        val initial = ByteArrayOutputStream().use { buffer ->
            DataOutputStream(buffer).use { output ->
                output.writeBytes("ORPCNN01")
                output.writeInt(0)
                output.writeInt(3)
                for (seed in listOf(42, 71, 105)) {
                    scales.forEach(output::writeFloat)
                    TemporalRetraining.initialWeights(seed).forEach(output::writeFloat)
                }
                // Identity correction while learning the backbone and collecting its residuals.
                listOf(0f, 0f, 1f, 1f, 0f, 0f, 1f, 1f).forEach(output::writeFloat)
                repeat(36) { output.writeFloat(0f) }
                repeat(2) { output.writeFloat(.75f) }
            }
            buffer.toByteArray()
        }
        val model = TemporalRetraining.optimize(initial, examples, epochs, true, check)
        fitCorrections(model, examples, check)
        return model
    }

    private fun scales(examples: List<TemporalRetraining.Example>, check: () -> Unit): FloatArray {
        val columns = Array(9) { Moments() }
        for (row in examples) {
            check()
            columns[0].add(row.angle)
            row.wave.forEachIndexed { index, value -> columns[1 + index % 6].add(value) }
            columns[7].add(row.speed)
            columns[8].add(row.grade)
        }
        return buildList {
            add(columns[0].mean)
            add(columns[0].scale)
            add(if (columns[0].constant) 1f else 0f)
            addAll(columns.slice(1..6).map { it.mean })
            addAll(columns.slice(1..6).map { it.scale })
            addAll(columns.slice(7..8).map { it.mean })
            addAll(columns.slice(7..8).map { it.scale })
        }.toFloatArray()
    }

    private fun fitCorrections(
        bytes: ByteArray, examples: List<TemporalRetraining.Example>, check: () -> Unit,
    ) {
        val model = TemporalTreadmillModel.read(bytes.inputStream())
        val residuals = examples.mapNotNull { row ->
            check()
            val base = model.predict(row.wave, row.angle.toDouble()) ?: return@mapNotNull null
            val weight = (10.0 - base.speedKmh).coerceIn(0.0, 1.0)
            if (weight == 0.0) return@mapNotNull null
            doubleArrayOf(base.speedKmh, base.settingGradePct, weight, row.speed - base.speedKmh, row.grade - base.settingGradePct)
        }
        if (residuals.size < 3) return
        val moments = Array(2) { index -> Moments().also { m -> residuals.forEach { m.add(it[index].toFloat()) } } }
        val buffer = ByteBuffer.wrap(bytes)
        buffer.position(bytes.size - 46 * 4)
        repeat(2) {
            moments.forEach { buffer.putFloat(it.mean) }
            moments.forEach { buffer.putFloat(it.scale) }
        }
        val speed = FloatArray(3)
        val grade = FloatArray(3)
        // Small regularized residual regressions, represented by the existing binary heads.
        repeat(80) {
            check()
            val gradients = Array(2) { FloatArray(3) }
            for (row in residuals) {
                val x = FloatArray(3) { i ->
                    if (i == 2) 1f else ((row[i].toFloat() - moments[i].mean) / moments[i].scale).coerceIn(-3f, 3f)
                }
                for ((axis, params) in listOf(speed, grade).withIndex()) {
                    val prediction = x.indices.sumOf { (params[it] * x[it]).toDouble() }
                    val error = (row[2] * prediction - row[3 + axis]).coerceIn(-.75, .75) * row[2]
                    for (i in x.indices) gradients[axis][i] += error.toFloat() * x[i]
                }
            }
            for ((axis, params) in listOf(speed, grade).withIndex()) {
                for (i in params.indices) params[i] -= .04f * (gradients[axis][i] / residuals.size + .15f * params[i])
            }
        }
        buffer.putFloat(speed[0]).putFloat(speed[1])
        repeat(14) { buffer.putFloat(0f) }
        buffer.putFloat(speed[2])
        repeat(7) { buffer.putFloat(0f) }
        buffer.putFloat(1f)
        repeat(8) { buffer.putFloat(0f) } // Remaining output weights and bias.
        grade.forEach { buffer.putFloat(it) }
    }

    private class Moments {
        private var count = 0
        private var sum = 0.0
        private var squares = 0.0
        val mean get() = (sum / count).toFloat()
        private val variance get() = (squares / count - (sum / count) * (sum / count)).coerceAtLeast(0.0)
        val constant get() = variance < 1e-12
        val scale get() = if (constant) 1f else sqrt(variance).toFloat()

        fun add(value: Float) {
            count++
            sum += value
            squares += value.toDouble() * value
        }
    }
}
