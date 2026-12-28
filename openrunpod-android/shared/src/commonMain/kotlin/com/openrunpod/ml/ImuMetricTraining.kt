package com.openrunpod.ml

import com.openrunpod.platform.toDegrees
import com.openrunpod.platform.toRadians
import kotlin.math.atan
import kotlin.math.tan

internal const val ML_MODEL_VERSION = 9
private const val DEFAULT_METRIC_LAMBDA = 0.35

internal data class TreadmillIncline(val initialAngleDegrees: Double, val settingPct: Double) {
    val actualGradePct get() = 100.0 * tan(toRadians(initialAngleDegrees)) + settingPct

    companion object {
        fun fromDeckOffset(deckOffsetPct: Double, settingPct: Double) =
            TreadmillIncline(toDegrees(atan(deckOffsetPct / 100.0)), settingPct)
    }
}

internal data class ImuMetricExample(
    val features: DoubleArray,
    val gradePct: Double?,
    val cadenceRpm: Double?,
    val calibratedFeatures: Map<SpeedInput, DoubleArray> = emptyMap(),
    val strideFeatures: DoubleArray? = null,
    val windowsByInput: Map<SpeedInput, List<DoubleArray>> = emptyMap(),
    val strideWindows: List<DoubleArray> = emptyList(),
    val strideMotion: List<StrideMotionExample> = emptyList(),
    val treadmillIncline: TreadmillIncline? = null,
    val zuptSpeed: ZuptCalibrationExample? = null,
) {
    fun featuresFor(input: SpeedInput) = if (input == SpeedInput.RAW) features else calibratedFeatures[input]
}

internal data class ZuptCalibrationExample(val rawMps: Double, val referenceMps: Double)

internal fun fitReplayZuptCalibration(examples: Collection<ImuMetricExample>): LinearModel? {
    val speeds = examples.mapNotNull(ImuMetricExample::zuptSpeed)
    if (speeds.size < 3 || speeds.maxOf { it.referenceMps } - speeds.minOf { it.referenceMps } < Trainer.MIN_LABEL_RANGE_MPS ||
        speeds.maxOf { it.rawMps } - speeds.minOf { it.rawMps } < Trainer.MIN_LABEL_RANGE_MPS) return null
    return Ridge.fit(speeds.map { doubleArrayOf(it.rawMps) }, speeds.map { it.referenceMps }.toDoubleArray(), lambda = 0.0)
}

internal data class ImuMetricPrediction(val gradePct: Double? = null, val cadenceRpm: Double? = null)

internal fun interface ImuMetricPredictor {
    fun predict(features: DoubleArray): Double
}

internal data class ImuMetricModels(val grade: ImuMetricPredictor?, val cadence: ImuMetricPredictor?) {
    fun predict(features: DoubleArray?) = ImuMetricPrediction(
        features?.let { grade?.predict(it) }?.takeIf(Double::isFinite),
        features?.let { cadence?.predict(it) }?.takeIf { it.isFinite() && it > 0.0 },
    )

    companion object {
        fun fit(
            examples: Collection<ImuMetricExample>,
            gradeLambda: Double = DEFAULT_METRIC_LAMBDA,
            features: (ImuMetricExample) -> DoubleArray? = ImuMetricExample::features,
        ) = fitWindows(examples, gradeLambda) { listOfNotNull(features(it)) }

        fun fitWindows(
            examples: Collection<ImuMetricExample>,
            gradeLambda: Double = DEFAULT_METRIC_LAMBDA,
            windows: (ImuMetricExample) -> List<DoubleArray>,
        ): ImuMetricModels = fit(examples, windows, gradeLambda) { rows, lambda ->
            val model = Ridge.fit(rows.map { it.first }, rows.map { it.second }.toDoubleArray(), lambda)
            ImuMetricPredictor { model.predict(it, clampFrom = 0) }
        }

        fun fitNeural(
            examples: Collection<ImuMetricExample>,
            windows: (ImuMetricExample) -> List<DoubleArray> = { listOf(it.features) },
            checkCancellation: () -> Unit,
        ): ImuMetricModels =
            fit(examples, windows, DEFAULT_METRIC_LAMBDA) { rows, _ ->
                NeuralSpeedModel.fitTargets(rows.map { it.first }, rows.map { it.second }.toDoubleArray(), checkCancellation)
                    ?.let { model -> ImuMetricPredictor(model::predict) }
            }

        private fun fit(
            examples: Collection<ImuMetricExample>,
            windows: (ImuMetricExample) -> List<DoubleArray>,
            gradeLambda: Double,
            train: (List<Pair<DoubleArray, Double>>, Double) -> ImuMetricPredictor?,
        ): ImuMetricModels {
            fun fitTarget(minSpread: Double, lambda: Double, target: (ImuMetricExample) -> Double?): ImuMetricPredictor? {
                val samples = examples.mapNotNull { row ->
                    val y = target(row) ?: return@mapNotNull null
                    val features = windows(row).takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    features to y
                }
                if (samples.size < 3 || samples.maxOf { it.second } - samples.minOf { it.second } < minSpread) return null
                return train(samples.flatMap { (features, target) -> features.map { it to target } }, lambda)
            }
            return ImuMetricModels(
                fitTarget(0.1, gradeLambda, ImuMetricExample::gradePct),
                fitTarget(1.0, DEFAULT_METRIC_LAMBDA, ImuMetricExample::cadenceRpm),
            )
        }
    }
}

// Keep a fixed number per recording so long sessions do not dominate the live-metric fit.
internal fun sampleImuMetricWindows(windows: List<DoubleArray>): List<DoubleArray> {
    return sampleEvenly(windows.filter { it.all(Double::isFinite) })
}

internal fun <T> sampleEvenly(valid: List<T>): List<T> {
    val count = 8
    if (valid.size <= count) return valid
    return List(count) { index -> valid[index * (valid.size - 1) / (count - 1)] }
}

internal fun meanImuFeatures(windows: List<DoubleArray>): DoubleArray? {
    if (windows.isEmpty()) return null
    return DoubleArray(windows.first().size) { axis -> windows.sumOf { it[axis] } / windows.size }
}

