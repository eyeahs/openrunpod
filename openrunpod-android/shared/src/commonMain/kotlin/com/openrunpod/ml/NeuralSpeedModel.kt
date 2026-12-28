package com.openrunpod.ml

import kotlin.math.sqrt
import kotlin.random.Random

/** Two ReLU layers and a linear speed output, trained on the same 2-second IMU features as raw ridge. */
internal class NeuralSpeedModel private constructor(private val regression: ImuNeuralRegression) {
    fun predict(features: DoubleArray): Double = regression.predict(features).single()

    companion object {
        fun fit(examples: List<RawSpeedExample>, checkCancellation: () -> Unit = {}): NeuralSpeedModel? =
            fitTargets(examples.map { it.features }, examples.map { it.speedMps }.toDoubleArray(), checkCancellation)

        fun fitTargets(features: List<DoubleArray>, values: DoubleArray, checkCancellation: () -> Unit): NeuralSpeedModel? {
            if (features.any { it.size != RAW_FEATURE_COUNT }) return null
            return ImuNeuralRegression.fit(features, values.map { doubleArrayOf(it) }, listOf(16, 8), checkCancellation)
                ?.let(::NeuralSpeedModel)
        }
    }
}

internal class ImuNeuralRegression private constructor(
    private val scaling: FeatureStandardization,
    private val targetMean: DoubleArray,
    private val targetStd: DoubleArray,
    private val layers: List<DenseLayer>,
) {
    fun predict(features: DoubleArray): DoubleArray {
        var activation = scaling.normalizeClipped(features, FEATURE_LIMIT)
        for (layer in layers) {
            val next = DoubleArray(layer.outputSize)
            layer.forward(activation, next)
            activation = next
        }
        return DoubleArray(activation.size) { targetMean[it] + targetStd[it] * activation[it] }
    }

    companion object {
        fun fit(
            features: List<DoubleArray>,
            values: List<DoubleArray>,
            hiddenLayers: List<Int>,
            checkCancellation: () -> Unit,
        ): ImuNeuralRegression? {
            val inputWidth = features.firstOrNull()?.size ?: return null
            if (inputWidth == 0 || features.size != values.size ||
                features.any { it.size != inputWidth || !it.all(Double::isFinite) }) return null
            val width = values.first().size
            if (width == 0 || values.any { it.size != width || !it.all(Double::isFinite) }) return null
            val targetMean = DoubleArray(width) { axis -> values.sumOf { it[axis] } / values.size }
            val targetStd = DoubleArray(width) { axis ->
                sqrt(values.sumOf { (it[axis] - targetMean[axis]) * (it[axis] - targetMean[axis]) } / values.size)
            }
            if (!targetStd.all(Double::isFinite) || targetStd.all { it < 1e-9 }) return null

            val scaling = FeatureStandardization.fit(features)
            val inputs = features.map { scaling.normalizeClipped(it, FEATURE_LIMIT) }
            val targets = values.map { row ->
                DoubleArray(width) { axis ->
                    val scale = if (targetStd[axis] >= 1e-9) targetStd[axis] else 1.0
                    (row[axis] - targetMean[axis]) / scale
                }
            }
            val random = Random(42)
            val sizes = listOf(inputWidth) + hiddenLayers + width
            val layers = sizes.zipWithNext().mapIndexed { i, (from, to) -> DenseLayer(from, to, i < hiddenLayers.size, random) }
            train(layers, inputs, targets, random, checkCancellation)
            return if (layers.all { layer -> layer.parameters.all(Double::isFinite) }) {
                ImuNeuralRegression(scaling, targetMean, targetStd, layers)
            } else null
        }

        private fun train(
            layers: List<DenseLayer>,
            inputs: List<DoubleArray>,
            targets: List<DoubleArray>,
            random: Random,
            checkCancellation: () -> Unit,
        ) {
            val order = inputs.indices.toMutableList()
            val activations = layers.map { DoubleArray(it.outputSize) }
            val deltas = layers.map { DoubleArray(it.outputSize) }
            val optimizers = layers.map { Adam(it) }
            repeat(100) {
                order.shuffle(random)
                for (start in order.indices step 32) {
                    checkCancellation()
                    val end = minOf(start + 32, order.size)
                    for (position in start until end) {
                        val row = order[position]
                        for (i in layers.indices) {
                            val input = if (i == 0) inputs[row] else activations[i - 1]
                            layers[i].forward(input, activations[i])
                        }
                        for (axis in targets[row].indices) deltas.last()[axis] = activations.last()[axis] - targets[row][axis]
                        for (i in layers.indices.reversed()) {
                            val input = if (i == 0) inputs[row] else activations[i - 1]
                            layers[i].backward(input, activations[i], deltas[i], deltas.getOrNull(i - 1), optimizers[i].gradient)
                        }
                    }
                    optimizers.forEach { it.step(end - start) }
                }
            }
        }
    }
}

private const val FEATURE_LIMIT = 4.0

private class DenseLayer(
    private val inputSize: Int,
    val outputSize: Int,
    private val relu: Boolean,
    random: Random,
) {
    private val rowSize = inputSize + 1
    private val initialLimit = sqrt(6.0 / (inputSize + outputSize))
    val parameters = DoubleArray(rowSize * outputSize) { index ->
        if (isBias(index)) 0.0 else (random.nextDouble() * 2 - 1) * initialLimit
    }

    fun isBias(index: Int) = index % rowSize == inputSize

    fun forward(input: DoubleArray, output: DoubleArray) {
        for (neuron in output.indices) {
            val row = neuron * rowSize
            var value = parameters[row + inputSize]
            for (i in input.indices) value += parameters[row + i] * input[i]
            output[neuron] = if (relu) value.coerceAtLeast(0.0) else value
        }
    }

    fun backward(
        input: DoubleArray,
        output: DoubleArray,
        outputDelta: DoubleArray,
        inputDelta: DoubleArray?,
        gradient: DoubleArray,
    ) {
        inputDelta?.fill(0.0)
        for (neuron in output.indices) {
            if (relu && output[neuron] <= 0.0) continue
            val delta = outputDelta[neuron]
            val row = neuron * rowSize
            gradient[row + inputSize] += delta
            for (i in input.indices) {
                gradient[row + i] += delta * input[i]
                if (inputDelta != null) inputDelta[i] += delta * parameters[row + i]
            }
        }
    }
}

/** Mini-batch Adam with L2 regularization on weights. */
private class Adam(private val layer: DenseLayer) {
    val gradient = DoubleArray(layer.parameters.size)
    private val first = DoubleArray(gradient.size)
    private val second = DoubleArray(gradient.size)
    private var beta1Product = 1.0
    private var beta2Product = 1.0

    fun step(batchSize: Int) {
        beta1Product *= 0.9
        beta2Product *= 0.999
        for (i in gradient.indices) {
            val weight = layer.parameters[i]
            val decay = if (layer.isBias(i)) 0.0 else 0.005 * weight
            val g = gradient[i] / batchSize + decay
            first[i] = 0.9 * first[i] + 0.1 * g
            second[i] = 0.999 * second[i] + 0.001 * g * g
            val mean = first[i] / (1 - beta1Product)
            val variance = second[i] / (1 - beta2Product)
            layer.parameters[i] -= 0.005 * mean / (sqrt(variance) + 1e-8)
        }
        gradient.fill(0.0)
    }
}
