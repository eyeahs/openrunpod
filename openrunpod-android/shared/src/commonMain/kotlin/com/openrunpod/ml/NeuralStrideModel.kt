package com.openrunpod.ml

import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln

internal val TREADMILL_HIDDEN_LAYERS = listOf(24, 12)

internal data class StrideMotion(val periodSeconds: Double, val horizontalMetres: Double, val verticalMetres: Double) {
    val speedMps get() = hypot(horizontalMetres, verticalMetres) / periodSeconds
    val gradePct get() = 100.0 * verticalMetres / horizontalMetres
    val cadenceRpm get() = 60.0 / periodSeconds

    companion object {
        fun fromBelt(speedMps: Double, gradePct: Double, periodSeconds: Double): StrideMotion? {
            if (!speedMps.isFinite() || speedMps <= 0.0 || !gradePct.isFinite() || periodSeconds !in 0.45..1.6) return null
            val slope = gradePct / 100.0
            val horizontal = speedMps * periodSeconds / hypot(1.0, slope)
            return StrideMotion(periodSeconds, horizontal, horizontal * slope)
        }
    }
}

internal data class StrideMotionExample(val features: DoubleArray, val motion: StrideMotion)

internal class NeuralStrideModel private constructor(
    private val regression: ImuNeuralRegression,
    private val treadmillInputs: InclineInputs?,
) {
    fun predict(features: DoubleArray, incline: TreadmillIncline? = null): StrideMotion? {
        val inputs = treadmillInputs?.augment(features, incline ?: return null) ?: features
        val (logPeriod, logHorizontal, vertical) = regression.predict(inputs)
        val result = StrideMotion(exp(logPeriod), exp(logHorizontal), vertical)
        return result.takeIf {
            it.periodSeconds in 0.45..1.6 && it.horizontalMetres.isFinite() && it.horizontalMetres > 0.0 &&
                it.speedMps in 0.0..(MAX_EXERCISE_SPEED_KMH * 1.2 / 3.6) && it.gradePct.isFinite()
        }
    }

    private class InclineInputs(private val constantAngle: Double?, private val constantSetting: Double?) {
        fun augment(features: DoubleArray, incline: TreadmillIncline): DoubleArray =
            features + doubleArrayOf(constantAngle ?: incline.initialAngleDegrees, constantSetting ?: incline.settingPct)

        companion object {
            fun from(inclines: List<TreadmillIncline>) = InclineInputs(
                constantValue(inclines.map(TreadmillIncline::initialAngleDegrees)),
                constantValue(inclines.map(TreadmillIncline::settingPct)),
            )

            private fun constantValue(values: List<Double>) = values.first().takeIf { values.max() - values.min() < 1e-6 }
        }
    }

    companion object {
        fun fit(records: Collection<ImuMetricExample>, checkCancellation: () -> Unit = {}): NeuralStrideModel? {
            val usable = records.filter { it.strideMotion.isNotEmpty() }
            return fit(usable, null, listOf(24, 12, 8), checkCancellation)
        }

        fun fitTreadmill(
            records: Collection<ImuMetricExample>,
            hiddenLayers: List<Int> = TREADMILL_HIDDEN_LAYERS,
            checkCancellation: () -> Unit = {},
        ): NeuralStrideModel? {
            val usable = records.filter { it.strideMotion.isNotEmpty() && it.treadmillIncline != null }
            if (usable.size < 3) return null
            val inputs = InclineInputs.from(usable.map { checkNotNull(it.treadmillIncline) })
            return fit(usable, inputs, hiddenLayers, checkCancellation)
        }

        private fun fit(
            records: List<ImuMetricExample>,
            treadmillInputs: InclineInputs?,
            hiddenLayers: List<Int>,
            checkCancellation: () -> Unit,
        ): NeuralStrideModel? {
            if (records.size < 3) return null
            val rows = records.flatMap { record ->
                record.strideMotion.map { (features, motion) ->
                    val inputs = treadmillInputs?.augment(features, checkNotNull(record.treadmillIncline)) ?: features
                    inputs to doubleArrayOf(ln(motion.periodSeconds), ln(motion.horizontalMetres), motion.verticalMetres)
                }
            }
            return ImuNeuralRegression.fit(
                rows.map { it.first },
                rows.map { it.second },
                hiddenLayers,
                checkCancellation,
            )?.let { NeuralStrideModel(it, treadmillInputs) }
        }
    }
}
