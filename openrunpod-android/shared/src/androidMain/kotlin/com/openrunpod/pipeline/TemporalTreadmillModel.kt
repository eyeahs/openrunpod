package com.openrunpod.pipeline

import com.openrunpod.protocol.PodProtocol
import java.io.DataInputStream
import java.io.InputStream
import kotlin.math.exp
import kotlin.math.round
import kotlin.math.tan
import kotlin.math.tanh

internal data class TemporalEstimate(val speedKmh: Double, val settingGradePct: Double) {
    fun actualGradePct(deckAngle: Double): Double = settingGradePct + 100 * tan(Math.toRadians(deckAngle))
}

internal class TemporalTreadmillModel private constructor(
    private val models: List<CnnGru>,
    private val speedScale: Scale,
    private val gradeScale: Scale,
    private val hidden: Dense,
    private val speedOutput: Dense,
    private val gradeCoefficients: FloatArray,
    private val caps: FloatArray,
    val knownSessions: Set<String>,
) {
    fun predict(wave: FloatArray, angle: Double): TemporalEstimate? = predictEnsemble(models, wave, angle)

    fun predictRunningWindow(wave: FloatArray, angle: Double, cutoffs: TreadmillCutoffs): TemporalEstimate? =
        if (wave.size == 4800 && hasRunningMotion(wave)) {
            predict(wave, angle)?.let { cutoffs.apply(it, correction(it)) }
        } else null

    fun correction(base: TemporalEstimate): TemporalEstimate {
        val slow = speedScale.transform(base)
        val sloped = gradeScale.transform(base)
        val speed = speedOutput.apply(hidden.apply(slow).map { tanh(it.toDouble()).toFloat() }.toFloatArray())[0]
        val grade = sloped[0] * gradeCoefficients[0] + sloped[1] * gradeCoefficients[1] + gradeCoefficients[2]
        return TemporalEstimate(speed.coerceIn(-caps[0], caps[0]).toDouble(), grade.coerceIn(-caps[1], caps[1]).toDouble())
    }

    private class Scale(private val mean: FloatArray, private val sd: FloatArray) {
        fun transform(value: TemporalEstimate) = floatArrayOf(
            ((value.speedKmh.toFloat() - mean[0]) / sd[0]).coerceIn(-3f, 3f),
            ((value.settingGradePct.toFloat() - mean[1]) / sd[1]).coerceIn(-3f, 3f),
        )
    }

    private class Dense(private val weights: FloatArray, private val bias: FloatArray) {
        fun apply(input: FloatArray): FloatArray = FloatArray(bias.size) { output ->
            var sum = bias[output]
            val offset = output * input.size
            for (i in input.indices) sum += input[i] * weights[offset + i]
            sum
        }
    }

    private class Conv(
        private val weights: FloatArray,
        private val bias: FloatArray,
        private val kernel: Int,
        private val channels: Int,
    ) {
        fun apply(input: FloatArray): FloatArray {
            val frames = input.size / channels
            val output = FloatArray(((frames + 1) / 2) * bias.size)
            for (frame in 0 until (frames + 1) / 2) {
                val first = 2 * frame - kernel / 2
                val low = maxOf(0, -first)
                val high = minOf(kernel, frames - first)
                for (channel in bias.indices) {
                    var sum = bias[channel]
                    for (i in 0 until channels) {
                        val filter = (channel * channels + i) * kernel
                        for (tap in low until high) {
                            sum += input[(first + tap) * channels + i] * weights[filter + tap]
                        }
                    }
                    output[frame * bias.size + channel] = maxOf(sum, 0f)
                }
            }
            return output
        }
    }

    internal class Gru(
        private val inputWeights: FloatArray,
        private val recurrentWeights: FloatArray,
        private val inputBias: FloatArray,
        private val recurrentBias: FloatArray,
    ) {
        fun apply(input: FloatArray): FloatArray {
            val hidden = FloatArray(16)
            val left = FloatArray(48)
            val right = FloatArray(48)
            for (frame in 0 until input.size / 24) {
                for (unit in 0 until 48) {
                    var x = inputBias[unit]
                    var h = recurrentBias[unit]
                    for (i in 0 until 24) x += input[frame * 24 + i] * inputWeights[unit * 24 + i]
                    for (i in 0 until 16) h += hidden[i] * recurrentWeights[unit * 16 + i]
                    left[unit] = x
                    right[unit] = h
                }
                for (i in hidden.indices) {
                    val reset = sigmoid(left[i] + right[i])
                    val update = sigmoid(left[16 + i] + right[16 + i])
                    val candidate = tanh((left[32 + i] + reset * right[32 + i]).toDouble()).toFloat()
                    hidden[i] = (1 - update) * candidate + update * hidden[i]
                }
            }
            return hidden
        }

        private fun sigmoid(x: Float) = (1.0 / (1.0 + exp(-x.toDouble()))).toFloat()
    }

    private class CnnGru(
        private val angleMean: Float,
        private val angleSd: Float,
        private val constantAngle: Boolean,
        private val waveMean: FloatArray,
        private val waveSd: FloatArray,
        private val outputMean: FloatArray,
        private val outputSd: FloatArray,
        private val convolutions: List<Conv>,
        private val gru: Gru,
        private val head: Dense,
    ) {
        fun predict(wave: FloatArray, angle: Double): TemporalEstimate {
            var sequence = FloatArray(wave.size) { i -> ((wave[i] - waveMean[i % 6]) / waveSd[i % 6]).coerceIn(-4f, 4f) }
            for (layer in convolutions) sequence = layer.apply(sequence)
            val input = gru.apply(sequence).copyOf(17)
            input[16] = if (constantAngle) 0f else ((angle.toFloat() - angleMean) / angleSd).coerceIn(-4f, 4f)
            val pred = head.apply(input)
            return TemporalEstimate(
                (pred[0] * outputSd[0] + outputMean[0]).toDouble(),
                (pred[1] * outputSd[1] + outputMean[1]).toDouble(),
            )
        }
    }

    companion object {
        const val ASSET = "treadmill-temporal-v1.bin"

        const val STARTUP_ASSET = "treadmill-startup-v1.bin"

        fun readStartup(stream: InputStream): (FloatArray, Double) -> TemporalEstimate? =
            DataInputStream(stream.buffered()).use { data ->
                require(ByteArray(8).also(data::readFully).decodeToString() == "ORPSHR01")
                val oneSecond = List(3) { readMember(data) }
                val twoSeconds = List(3) { readMember(data) }
                require(data.read() == -1)
                val predict: (FloatArray, Double) -> TemporalEstimate? = { wave, angle ->
                    when (wave.size) {
                        600 -> predictEnsemble(oneSecond, wave, angle)
                        1200 -> predictEnsemble(twoSeconds, wave, angle)
                        else -> null
                    }
                }
                predict
            }

        private fun DataInputStream.floats(count: Int) = FloatArray(count) {
            readFloat().also { require(it.isFinite()) }
        }

        private fun predictEnsemble(models: List<CnnGru>, wave: FloatArray, angle: Double): TemporalEstimate? {
            val estimates = models.map { it.predict(wave, angle) }
                .filter { it.speedKmh > 0 && it.speedKmh <= 36 && it.settingGradePct in -30.0..30.0 }
            if (estimates.isEmpty()) return null
            return TemporalEstimate(estimates.map { it.speedKmh }.average(), estimates.map { it.settingGradePct }.average())
        }

        private fun readMember(data: DataInputStream): CnnGru {
            val angleMean = data.readFloat()
            val angleSd = data.readFloat()
            val constantAngle = data.readFloat() == 1f
            val waveMean = data.floats(6)
            val waveSd = data.floats(6)
            val outputMean = data.floats(2)
            val outputSd = data.floats(2)
            require(angleMean.isFinite() && angleSd > 0 && waveSd.all { it > 0 } && outputSd.all { it > 0 })
            val convolutions = listOf(
                Conv(data.floats(16 * 6 * 9), data.floats(16), 9, 6),
                Conv(data.floats(24 * 16 * 7), data.floats(24), 7, 16),
                Conv(data.floats(24 * 24 * 5), data.floats(24), 5, 24),
            )
            val gru = Gru(data.floats(48 * 24), data.floats(48 * 16), data.floats(48), data.floats(48))
            return CnnGru(angleMean, angleSd, constantAngle, waveMean, waveSd, outputMean, outputSd,
                convolutions, gru, Dense(data.floats(2 * 17), data.floats(2)))
        }
        fun read(stream: InputStream): TemporalTreadmillModel = DataInputStream(stream.buffered()).use { data ->
            val header = ByteArray(8).also(data::readFully)
            require(header.decodeToString() == "ORPCNN01")
            val seenCount = data.readInt()
            require(seenCount in 0..1000)
            val sessions = List(seenCount) { data.readUTF() }.toSet()
            require(data.readInt() == 3)
            val models = List(3) { readMember(data) }
            val speed = Scale(data.floats(2), data.floats(2).also { require(it.all { v -> v > 0 }) })
            val grade = Scale(data.floats(2), data.floats(2).also { require(it.all { v -> v > 0 }) })
            TemporalTreadmillModel(models, speed, grade, Dense(data.floats(16), data.floats(8)), Dense(data.floats(8), data.floats(1)),
                data.floats(3), data.floats(2).also { require(it.all { v -> v > 0 }) }, sessions).also { require(data.read() == -1) }
        }
    }
}

/** Resample completed two-second raw blocks into the trailing eight-second model input. */
internal class TemporalImuWindow {
    private val raw = ShortArray(2600 * 6)
    private val blocks = ArrayDeque<FloatArray>(4)
    private var samples = 0
    private var duration = 0.0

    private var firstEstimateEmitted = false

    fun push(axes: ShortArray, offset: Int, dt: Double, startup: Boolean = false): FloatArray? {
        append(axes, offset)
        duration += dt
        if (duration + 1e-9 >= 2) return acceptBlock() ?: blocks.lastOrNull().takeIf { startup }
        if (startup && blocks.isEmpty() && !firstEstimateEmitted && duration + 1e-9 >= 1 && samples >= 100) {
            firstEstimateEmitted = true
            return resample(100)
        }
        return null
    }

    fun append(axes: ShortArray, offset: Int) {
        if (samples >= raw.size / 6) reset()
        axes.copyInto(raw, samples * 6, offset, offset + 6)
        samples++
    }

    fun acceptBlock(): FloatArray? {
        if (samples < 200) {
            reset()
            return null
        }
        val block = resample(200)
        samples = 0
        duration = 0.0
        if (blocks.size == 4) blocks.removeFirst()
        blocks.addLast(block)
        if (blocks.size < 4) return null
        val result = FloatArray(800 * 6)
        blocks.forEachIndexed { index, values -> values.copyInto(result, index * values.size) }
        return result
    }

    private fun resample(bins: Int): FloatArray {
        val block = FloatArray(bins * 6)
        for (bin in 0 until bins) {
            val start = round(bin * samples / bins.toDouble()).toInt()
            val end = round((bin + 1) * samples / bins.toDouble()).toInt()
            for (axis in 0 until 6) {
                var sum = 0
                for (index in start until end) sum += raw[index * 6 + axis]
                block[bin * 6 + axis] = sum.toFloat() / (end - start)
            }
        }
        return block
    }

    fun reset() {
        samples = 0
        duration = 0.0
        blocks.clear()
        firstEstimateEmitted = false
    }
}

internal fun hasRunningMotion(wave: FloatArray): Boolean {
    val samples = wave.size / 6
    val gyroVariance = (0..2).sumOf { axis ->
        var sum = 0.0
        var squares = 0.0
        for (index in axis until wave.size step 6) {
            val gyro = wave[index].toDouble()
            sum += gyro
            squares += gyro * gyro
        }
        val mean = sum / samples
        squares / samples - mean * mean
    }
    val minimumRms = 20.0 / PodProtocol.GYRO_DPS_PER_LSB
    return gyroVariance >= minimumRms * minimumRms
}
