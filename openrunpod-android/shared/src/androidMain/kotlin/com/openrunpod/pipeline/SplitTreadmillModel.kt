package com.openrunpod.pipeline

import java.io.DataInputStream
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

internal class SplitTreadmillModel private constructor(
    private val speed: (FloatArray, Double) -> Double,
    private val grade: (FloatArray, Double) -> Double,
    private val applyGradeCorrection: Boolean,
    private val switchingEstimate: ((FloatArray, Double, SpeedSwitch?, Long) -> TemporalEstimate)? = null,
) {
    fun predict(
        wave: FloatArray, angle: Double, speedSwitch: SpeedSwitch? = null, elapsedMs: Long = 0,
    ): TemporalEstimate? {
        if (wave.size != 4800 || !hasRunningMotion(wave)) {
            speedSwitch?.reset()
            return null
        }
        switchingEstimate?.let { estimate ->
            return estimate(wave, angle, speedSwitch, elapsedMs).takeIf {
                it.speedKmh > 0 && it.speedKmh <= 36.0 && it.settingGradePct in -30.0..30.0
            }
        }
        val kmh = speed(wave, angle)
        val correction = if (applyGradeCorrection) gradeCorrectionPct(kmh) else 0.0
        val pct = grade(wave, angle) - correction
        return if (kmh > 0 && kmh <= 36.0 && pct in -30.0..30.0) TemporalEstimate(kmh, pct) else null
    }

    internal class SpeedSwitch {
        private var highSince: Long? = null
        private var lastTime: Long? = null
        private var blend = 0.0

        @Synchronized
        fun reset() {
            highSince = null
            lastTime = null
            blend = 0.0
        }

        @Synchronized
        fun weight(primary: Double, time: Long): Double {
            val elapsed = lastTime?.let { time - it } ?: 0L
            if (elapsed < 0) return blend
            if (elapsed > 3_500) reset()
            lastTime = time
            if (!primary.isFinite() || primary !in 0.0..36.0) {
                reset()
                return 0.0
            }
            if (primary >= 12.0 && highSince == null) highSince = time
            val since = highSince
            if (primary < 11.5 || (primary < 12.0 && since != null && time - since < 3_000)) {
                highSince = null
            }
            val start = highSince
            if (start != null && time - start >= 3_000) {
                blend = maxOf(blend, ((time - start - 3_000) / 4_000.0).coerceAtMost(1.0))
            } else {
                blend = (blend - elapsed / 4_000.0).coerceAtLeast(0.0)
            }
            return blend
        }
    }

    private class Scales(
        val mean: FloatArray, val sd: FloatArray, val angleMean: Float, val angleSd: Float,
        val outputMean: Float, val outputSd: Float,
    ) {
        fun wave(raw: FloatArray, frames: Int): FloatArray {
            val offset = raw.size - frames * 6
            val channels = mean.size
            return FloatArray(frames * channels) { index ->
                val channel = index % channels
                val start = offset + index / channels * 6
                val value = if (channel < 6) raw[start + channel] else {
                    val axis = start + (channel - 6) * 3
                    sqrt(raw[axis] * raw[axis] + raw[axis + 1] * raw[axis + 1] + raw[axis + 2] * raw[axis + 2])
                }
                ((value - mean[channel]) / sd[channel]).coerceIn(-4f, 4f)
            }
        }

        fun angle(value: Double) = ((value.toFloat() - angleMean) / angleSd).coerceIn(-4f, 4f)
        fun output(value: Float) = (value * outputSd + outputMean).toDouble()
    }

    private class Layer(val inputs: Int, val weights: FloatArray, val bias: FloatArray) {
        fun dense(x: FloatArray) = FloatArray(bias.size) { out ->
            var sum = bias[out]
            for (i in x.indices) sum += x[i] * weights[out * inputs + i]
            sum
        }

        fun convolve(
            x: FloatArray, kernel: Int, stride: Int = 1, dilation: Int = 1,
            causal: Boolean = false, depthwise: Boolean = false,
        ): FloatArray {
            val channels = if (depthwise) bias.size else inputs
            val frames = x.size / channels
            val output = FloatArray((frames + stride - 1) / stride * bias.size)
            val padding = if (causal) kernel - 1 else kernel / 2
            for (frame in 0 until output.size / bias.size) {
                val start = frame * stride - padding * dilation
                for (out in bias.indices) {
                    var sum = bias[out]
                    for (tap in 0 until kernel) {
                        val time = start + tap * dilation
                        if (time !in 0 until frames) continue
                        if (depthwise) {
                            sum += x[time * channels + out] * weights[out * kernel + tap]
                        } else {
                            for (channel in 0 until inputs) {
                                sum += x[time * inputs + channel] * weights[(out * inputs + channel) * kernel + tap]
                            }
                        }
                    }
                    output[frame * bias.size + out] = sum
                }
            }
            return output
        }
    }

    companion object {
        internal fun gradeCorrectionPct(speedKmh: Double): Double {
            val speed = speedKmh.coerceIn(6.0, 15.0)
            // Quadratic through (6, 0.05), (10, 0.20), and (15, 0).
            return (15.0 - speed) * (0.05 * (10.0 - speed) / 36.0 + 0.20 * (speed - 6.0) / 20.0)
        }

        const val ASSET = "treadmill-split-v8.bin"

        fun read(input: InputStream): SplitTreadmillModel = DataInputStream(input.buffered()).use { data ->
            val format = ByteArray(8).also(data::readFully).decodeToString()
            require(format in setOf("ORPSPL01", "ORPSPL02", "ORPSPL03", "ORPSPL04", "ORPSPL05", "ORPSPL06", "ORPSPL07", "ORPSPL08"))
            fun floats(count: Int) = FloatArray(count) { data.readFloat().also { require(it.isFinite()) } }
            fun scales(channels: Int = 8) = Scales(
                floats(channels), floats(channels), data.readFloat(), data.readFloat(), data.readFloat(), data.readFloat(),
            )
                .also { require(it.sd.all { sd -> sd > 0 } && it.angleSd > 0) }
            fun layer(inputs: Int, outputs: Int, kernel: Int = 1) =
                Layer(inputs, floats(inputs * outputs * kernel), floats(outputs))

            fun readTcn(frames: Int): Pair<(FloatArray, Double) -> FloatArray, (FloatArray) -> Double> {
                val speedScale = scales()
                val stem = layer(8, 24)
                val blocks = List(5) { layer(24, 24, 5) to layer(24, 24, 5) }
                val speedHidden = layer(73, 8)
                val speedHead = layer(8, 1)
                val features: (FloatArray, Double) -> FloatArray = { wave, angle ->
                    val x = stem.convolve(speedScale.wave(wave, frames), 1)
                    for ((i, block) in blocks.withIndex()) {
                        val y = block.first.convolve(x, 5, dilation = 1 shl i).activate(::gelu)
                        val z = block.second.convolve(y, 5, dilation = 1 shl i).activate(::gelu)
                        for (j in x.indices) x[j] += z[j]
                    }
                    poolTcn(x, frames, speedScale.angle(angle))
                }
                val predict: (FloatArray) -> Double = { pooled ->
                    speedScale.output(speedHead.dense(speedHidden.dense(pooled).activate(::gelu))[0])
                }
                return features to predict
            }

            val (speedFeatures, speedHead) = readTcn(300)
            val speed: (FloatArray, Double) -> Double = { wave, angle -> speedHead(speedFeatures(wave, angle)) }
            val sixSecondGrade = format == "ORPSPL05" || format == "ORPSPL06"
            val residualGru = sixSecondGrade || format == "ORPSPL03" || format == "ORPSPL04"
            val gradeChannels = if (residualGru && !sixSecondGrade) 6 else 8
            val gradeScale = scales(gradeChannels)
            fun readResidualGru(scale: Scales, channels: Int, frames: Int, linear: Boolean): (FloatArray, Double) -> Double {
                val convs = listOf(layer(channels, 16, 9), layer(16, 24, 7), layer(24, 24, 5))
                val residual = layer(24, 24, 3)
                val gru = TemporalTreadmillModel.Gru(floats(48 * 24), floats(48 * 16), floats(48), floats(48))
                val hidden = if (linear) null else layer(17, 8)
                val head = layer(if (linear) 17 else 8, 1)
                return { wave, angle ->
                    var x = scale.wave(wave, frames)
                    for ((i, conv) in convs.withIndex()) {
                        x = conv.convolve(x, 9 - 2 * i, stride = 2).activate(::relu)
                    }
                    val branch = residual.convolve(x, 3).activate(::relu)
                    for (i in x.indices) x[i] += branch[i]
                    val features = gru.apply(x) + scale.angle(angle)
                    val input = hidden?.dense(features)?.activate(::relu) ?: features
                    scale.output(head.dense(input)[0])
                }
            }

            val grade: (FloatArray, Double) -> Double = if (residualGru) {
                readResidualGru(gradeScale, gradeChannels, if (sixSecondGrade) 600 else 800, linear = false)
            } else if (format == "ORPSPL02") {
                val gradeStem = layer(8, 24)
                val gradeBlocks = List(5) { List(2) { layer(1, 24, 5) to layer(24, 24) } }
                val hidden = layer(73, 8)
                val head = layer(8, 1)
                val predict: (FloatArray, Double) -> Double = { wave, angle ->
                    val frames = 400
                    val x = gradeStem.convolve(gradeScale.wave(wave, frames), 1)
                    for ((index, block) in gradeBlocks.withIndex()) {
                        var y = x
                        for ((depth, point) in block) {
                            y = depth.convolve(y, 5, dilation = 1 shl index, causal = true, depthwise = true)
                            y = point.convolve(y, 1).activate(::gelu)
                        }
                        for (j in x.indices) x[j] += y[j]
                    }
                    val pooled = poolTcn(x, frames, gradeScale.angle(angle))
                    gradeScale.output(head.dense(hidden.dense(pooled).activate(::gelu))[0])
                }
                predict
            } else {
                val gradeConvs = listOf(layer(8, 16, 9), layer(16, 24, 7), layer(24, 24, 5))
                val squeeze = layer(24, 6)
                val excite = layer(6, 24)
                val gru = TemporalTreadmillModel.Gru(floats(48 * 24), floats(48 * 16), floats(48), floats(48))
                val gradeHead = layer(17, 1)
                val predict: (FloatArray, Double) -> Double = { wave, angle ->
                    var x = gradeScale.wave(wave, 800)
                    for ((i, conv) in gradeConvs.withIndex()) {
                        x = conv.convolve(x, 9 - 2 * i, stride = 2).activate(::relu)
                    }
                    val weights = excite.dense(squeeze.dense(FloatArray(24) { channel ->
                        (0 until x.size / 24).sumOf { x[it * 24 + channel].toDouble() }.toFloat() / (x.size / 24)
                    }).activate(::relu)).activate { (1.0 / (1.0 + exp(-it.toDouble()))).toFloat() }
                    for (i in x.indices) x[i] *= weights[i % 24]
                    gradeScale.output(gradeHead.dense(gru.apply(x) + gradeScale.angle(angle))[0])
                }
                predict
            }
            if (format == "ORPSPL07" || format == "ORPSPL08") {
                val newGrade: (FloatArray, Double, FloatArray) -> Double = if (format == "ORPSPL08") {
                    val predict = readResidualGru(scales(), 8, 800, linear = true)
                    val estimate: (FloatArray, Double, FloatArray) -> Double = { wave, angle, _ -> predict(wave, angle) }
                    estimate
                } else {
                    val gradeMean = floats(1)[0]
                    val gradeSd = floats(1)[0]
                    require(gradeSd > 0)
                    val hidden = layer(73, 8)
                    val output = layer(8, 1)
                    val estimate: (FloatArray, Double, FloatArray) -> Double = { _, _, features ->
                        (output.dense(hidden.dense(features).activate(::gelu))[0] * gradeSd + gradeMean).toDouble()
                    }
                    estimate
                }
                require(data.read() == -1)
                return@use SplitTreadmillModel(speed, grade, applyGradeCorrection = false) { wave, angle, switch, time ->
                    val features = speedFeatures(wave, angle)
                    val primary = speedHead(features)
                    val weight = switch?.weight(primary, time) ?: 0.0
                    val secondary = if (weight > 0) grade(wave, angle) else primary
                    val kmh = if (secondary > 0 && secondary <= 36.0) primary + weight * (secondary - primary) else primary
                    TemporalEstimate(kmh, newGrade(wave, angle, features))
                }
            }
            val combinedSpeed = if (format == "ORPSPL04" || format == "ORPSPL06") {
                val fallbackPeriod = data.readFloat().toDouble()
                require(fallbackPeriod.isFinite() && fallbackPeriod in 0.44..1.11)
                val (assistantFeatures, assistantHead) = readTcn(800)
                val predict: (FloatArray, Double) -> Double = { wave, angle ->
                    val primary = speed(wave, angle)
                    val weight = maxOf(bandWeight(primary, 6.0), bandWeight(primary, 12.0))
                    if (weight > 0) {
                        val auxiliary = assistantHead(assistantFeatures(wave, angle)) * 3.6 / stridePeriod(wave, fallbackPeriod)
                        if (auxiliary in 0.0..36.0) primary + weight * (auxiliary - primary) else primary
                    } else primary
                }
                predict
            } else speed
            require(data.read() == -1)
            SplitTreadmillModel(combinedSpeed, grade, applyGradeCorrection = format == "ORPSPL01")
        }

        internal fun bandWeight(speed: Double, start: Double): Double =
            0.5 * minOf((speed - start) / 0.25, (start + 1 - speed) / 0.25).coerceIn(0.0, 1.0)

        private fun stridePeriod(wave: FloatArray, fallback: Double): Double {
            val energy = DoubleArray(300) { frame ->
                val i = (500 + frame) * 6
                sqrt((0..2).sumOf { axis -> wave[i + axis].toDouble() * wave[i + axis] })
            }
            val mean = energy.average()
            for (i in energy.indices) energy[i] -= mean
            val scores = DoubleArray(68) { offset ->
                val lag = offset + 44
                var dot = 0.0
                var left = 0.0
                var right = 0.0
                for (i in 0 until energy.size - lag) {
                    val a = energy[i]
                    val b = energy[i + lag]
                    dot += a * b
                    left += a * a
                    right += b * b
                }
                dot / (sqrt(left) * sqrt(right)).coerceAtLeast(1e-9)
            }
            val peak = (1 until scores.lastIndex).filter { scores[it] >= scores[it - 1] && scores[it] >= scores[it + 1] }
                .maxByOrNull { scores[it] }
            return if (peak != null && scores[peak] >= 0.35) (peak + 44) / 100.0 else fallback
        }

        private fun poolTcn(x: FloatArray, frames: Int, angle: Float): FloatArray {
            val pooled = FloatArray(73)
            for (channel in 0 until 24) {
                var sum = 0.0
                var squares = 0.0
                var max = Float.NEGATIVE_INFINITY
                for (frame in 0 until frames) {
                    val value = x[frame * 24 + channel]
                    sum += value
                    squares += value.toDouble() * value
                    max = maxOf(max, value)
                }
                val mean = sum / frames
                pooled[channel] = mean.toFloat()
                pooled[24 + channel] = max
                pooled[48 + channel] = sqrt((squares / frames - mean * mean).coerceAtLeast(0.0)).toFloat()
            }
            pooled[72] = angle
            return pooled
        }

        private fun relu(x: Float) = maxOf(0f, x)

        // Abramowitz–Stegun 7.1.26 approximation of erf for GELU.
        private fun gelu(x: Float): Float {
            val a = abs(x.toDouble()) / sqrt(2.0)
            val t = 1.0 / (1.0 + 0.3275911 * a)
            val tail = (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t -
                0.284496736) * t + 0.254829592) * t * exp(-a * a)
            return (x * if (x >= 0) (1.0 - tail / 2) else tail / 2).toFloat()
        }

        private inline fun FloatArray.activate(fn: (Float) -> Float): FloatArray {
            for (i in indices) this[i] = fn(this[i])
            return this
        }
    }
}
