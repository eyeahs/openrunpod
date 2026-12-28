package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import android.util.AtomicFile
import com.openrunpod.data.SessionStore
import com.openrunpod.data.SessionReplay
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlin.random.Random

/** Backpropagate through the packaged network, keeping its normalization and asset format. */
internal object TemporalRetraining {
    internal data class Example(val wave: FloatArray, val angle: Float, val speed: Float, val grade: Float, val session: String)
    private data class Conv(val inputs: Int, val outputs: Int, val kernel: Int, val offset: Int) {
        val bias get() = offset + inputs * outputs * kernel
    }

    private val convolutions = buildList {
        add(Conv(6, 16, 9, 0))
        add(Conv(16, 24, 7, last().bias + last().outputs))
        add(Conv(24, 24, 5, last().bias + last().outputs))
    }
    private val gruInput = convolutions.last().bias + 24
    private val gruRecurrent = gruInput + 48 * 24
    private val gruInputBias = gruRecurrent + 48 * 16
    private val gruRecurrentBias = gruInputBias + 48
    private val head = gruRecurrentBias + 48
    internal val parameterCount = head + 36

    internal fun initialWeights(seed: Int): FloatArray {
        val random = Random(seed)
        val weights = FloatArray(parameterCount)
        fun initialize(offset: Int, size: Int, fanIn: Int, fanOut: Int) {
            val bound = sqrt(6f / (fanIn + fanOut))
            for (i in offset until offset + size) weights[i] = (2 * random.nextFloat() - 1) * bound
        }
        for (conv in convolutions) {
            initialize(conv.offset, conv.bias - conv.offset, conv.inputs * conv.kernel, conv.outputs * conv.kernel)
        }
        initialize(gruInput, 48 * 24, 24, 16)
        initialize(gruRecurrent, 48 * 16, 16, 16)
        initialize(head, 34, 17, 2)
        return weights
    }

    fun train(asset: ByteArray, store: SessionStore, check: () -> Unit): ByteArray =
        optimize(asset, examples(store, emptySet(), 8, 160, check), 3, false, check)

    internal fun examples(
        store: SessionStore, excludedDates: Set<String>, perCondition: Int, limit: Int, check: () -> Unit,
    ): List<Example> {
        val byCondition = linkedMapOf<Pair<Int, Int>, MutableList<Example>>()
        for (dir in store.root.listFiles().orEmpty().sortedByDescending { it.name }) {
            check()
            if (dir.name.substringBefore('_') in excludedDates) continue
            val case = ImuTrainingRecording.speedCase(dir.name) ?: continue
            if (case.speed <= 0 || ImuTrainingRecording.isWalking(dir) ||
                ImuTrainingRecording.purpose(dir) == TreadmillCapture.Validation) continue
            val examples = try {
                collect(dir, check)
            } catch (_: IllegalArgumentException) {
                continue
            } catch (_: java.io.IOException) {
                continue
            }
            val bucket = byCondition.getOrPut(trainingBucket(case)) { mutableListOf() }
            bucket.addAll(examples.take((perCondition - bucket.size).coerceAtLeast(0)))
        }
        val buckets = byCondition.values.filter { it.isNotEmpty() }
        val examples = (0 until perCondition).flatMap { i -> buckets.mapNotNull { it.getOrNull(i) } }.take(limit)
        require(buckets.size >= 3 && examples.size >= 12 &&
            examples.map { it.speed }.distinct().size >= 2 && examples.map { it.grade }.distinct().size >= 2) {
            localized("전면 재학습에는 속도와 경사가 다른 러닝 조건 3개 이상과 연속 8초 구간 12개 이상이 필요합니다.", "Full retraining needs at least three running conditions with varied speeds and grades, and 12 continuous eight-second windows.")
        }
        return examples
    }

    internal fun optimize(
        asset: ByteArray, examples: List<Example>, epochs: Int, fromScratch: Boolean, check: () -> Unit,
    ): ByteArray {
        require(epochs > 0)
        TemporalTreadmillModel.read(asset.inputStream())
        val result = asset.copyOf()
        val bytes = ByteBuffer.wrap(result)
        bytes.position(8)
        val known = List(bytes.int) {
            ByteArray(bytes.short.toInt() and 65535).also(bytes::get).decodeToString()
        }
        val membersOffset = bytes.position()
        require(bytes.int == 3)
        repeat(3) { member ->
            val scales = FloatArray(19) { bytes.float }
            val start = bytes.position()
            val weights = FloatArray(parameterCount) { bytes.float }
            val prior = weights.copyOf()
            val moments = FloatArray(weights.size)
            val squares = FloatArray(weights.size)
            var firstDecay = 1f
            var secondDecay = 1f
            val random = Random(42 + member)
            repeat(epochs) {
                for (batch in examples.shuffled(random).chunked(if (fromScratch) 8 else 4)) {
                    val gradient = FloatArray(weights.size)
                    for (example in batch) {
                        check()
                        accumulate(weights, scales, example, gradient)
                    }
                    firstDecay *= .9f
                    secondDecay *= .999f
                    for (i in weights.indices) {
                        val anchor = if (fromScratch) 0f else .02f * (weights[i] - prior[i])
                        val g = (gradient[i] / batch.size + anchor).coerceIn(-1f, 1f)
                        moments[i] = .9f * moments[i] + .1f * g
                        squares[i] = .999f * squares[i] + .001f * g * g
                        weights[i] -= (if (fromScratch) .001f else .0002f) * (moments[i] / (1 - firstDecay)) /
                            (sqrt(squares[i] / (1 - secondDecay)) + 1e-8f)
                    }
                }
            }
            require(weights.all(Float::isFinite)) { localized("학습 결과가 유효하지 않습니다.", "Invalid training results.") }
            weights.forEachIndexed { i, value -> bytes.putFloat(start + 4 * i, value) }
        }
        val sessions = (known + examples.map { it.session }).distinct()
        require(sessions.size <= 1000)
        return ByteArrayOutputStream().use { stream ->
            DataOutputStream(stream).use { output ->
                output.write(result, 0, 8)
                output.writeInt(sessions.size)
                sessions.forEach(output::writeUTF)
                output.write(result, membersOffset, result.size - membersOffset)
            }
            stream.toByteArray()
        }
    }

    internal fun collect(dir: File, check: () -> Unit): List<Example> {
        val recording = ImuTrainingRecording(dir, respectTrainingExclusions = true)
        val incline = recording.treadmillIncline ?: return emptyList()
        val speed = recording.labels.events.map { it.labelKmh }.distinct().singleOrNull() ?: return emptyList()
        if (!speed.isFinite() || speed <= 0 || recording.labels.voids.isNotEmpty() ||
            speed <= 6.5 && SessionReplay.meta(dir, "gait") != TreadmillGait.Running.title) return emptyList()
        val window = TemporalImuWindow()
        val examples = mutableListOf<Example>()
        var samples = 0
        var invalid = false
        var blocks = 0
        recording.forEachSample(onWindowEnd = {
            if (!invalid) window.acceptBlock()?.let {
                if (++blocks % 2 == 1 && hasRunningMotion(it)) examples += Example(
                    it, incline.initialAngleDegrees.toFloat(), speed.toFloat(), incline.settingPct.toFloat(), dir.name,
                )
            }
            samples = 0
            invalid = false
        }) { _, axes, _, gap ->
            if (samples++ == 0) check()
            if (gap) {
                window.reset()
                invalid = samples > 1
            }
            if (!invalid) window.append(axes, 0)
        }
        return examples
    }

    private fun sigmoid(x: Float) = 1f / (1f + exp(-x))
    private fun accumulate(w: FloatArray, s: FloatArray, e: Example, g: FloatArray) {
        val wave = FloatArray(e.wave.size) { ((e.wave[it] - s[3 + it % 6]) / s[9 + it % 6]).coerceIn(-4f, 4f) }
        val activations = mutableListOf(wave)
        for (c in convolutions) {
            val input = activations.last()
            val frames = input.size / c.inputs
            val output = FloatArray(frames / 2 * c.outputs)
            for (t in 0 until frames / 2) for (o in 0 until c.outputs) {
                var sum = w[c.bias + o]
                for (k in 0 until c.kernel) {
                    val source = 2 * t + k - c.kernel / 2
                    if (source !in 0 until frames) continue
                    for (i in 0 until c.inputs) sum += input[source * c.inputs + i] * w[c.offset + (o * c.inputs + i) * c.kernel + k]
                }
                output[t * c.outputs + o] = sum.coerceAtLeast(0f)
            }
            activations += output
        }
        val x = activations.last()
        val steps = x.size / 24
        val h = Array(steps + 1) { FloatArray(16) }
        val gates = Array(steps) { FloatArray(48) }
        val candidateRecurrent = Array(steps) { FloatArray(16) }
        for (t in 0 until steps) {
            val a = gates[t]
            for (j in a.indices) {
                var left = w[gruInputBias + j]
                var right = w[gruRecurrentBias + j]
                for (k in 0 until 24) left += w[gruInput + j * 24 + k] * x[t * 24 + k]
                for (k in 0 until 16) right += w[gruRecurrent + j * 16 + k] * h[t][k]
                if (j < 32) a[j] = sigmoid(left + right)
                else {
                    val k = j - 32
                    candidateRecurrent[t][k] = right
                    a[j] = tanh(left + a[k] * right)
                    h[t + 1][k] = (1 - a[16 + k]) * a[j] + a[16 + k] * h[t][k]
                }
            }
        }
        val features = h.last().copyOf(17)
        features[16] = if (s[2] == 1f) 0f else ((e.angle - s[0]) / s[1]).coerceIn(-4f, 4f)
        var dh = FloatArray(16)
        for ((axis, label) in listOf(e.speed, e.grade).withIndex()) {
            val offset = head + 17 * axis
            var estimate = w[head + 34 + axis]
            for (i in features.indices) estimate += w[offset + i] * features[i]
            val error = (estimate - (label - s[15 + axis]) / s[17 + axis]).coerceIn(-.5f, .5f)
            g[head + 34 + axis] += error
            for (i in features.indices) g[offset + i] += error * features[i]
            for (i in dh.indices) dh[i] += error * w[offset + i]
        }
        var dx = FloatArray(x.size)
        for (t in steps - 1 downTo 0) {
            val a = gates[t]
            val previous = FloatArray(16)
            val dLeft = FloatArray(48)
            for (k in 0 until 16) {
                val r = a[k]
                val u = a[16 + k]
                val n = a[32 + k]
                dLeft[32 + k] = dh[k] * (1 - u) * (1 - n * n)
                dLeft[k] = dLeft[32 + k] * candidateRecurrent[t][k] * r * (1 - r)
                dLeft[16 + k] = dh[k] * (h[t][k] - n) * u * (1 - u)
                previous[k] = dh[k] * u
            }
            for (j in dLeft.indices) {
                val l = dLeft[j]
                val r = if (j < 32) l else l * a[j - 32]
                g[gruInputBias + j] += l
                g[gruRecurrentBias + j] += r
                for (k in 0 until 24) {
                    val p = gruInput + j * 24 + k
                    g[p] += l * x[t * 24 + k]
                    dx[t * 24 + k] += l * w[p]
                }
                for (k in 0 until 16) {
                    val p = gruRecurrent + j * 16 + k
                    g[p] += r * h[t][k]
                    previous[k] += r * w[p]
                }
            }
            dh = previous
        }
        for (layer in convolutions.indices.reversed()) {
            val c = convolutions[layer]
            val input = activations[layer]
            val output = activations[layer + 1]
            val frames = input.size / c.inputs
            val gradient = FloatArray(input.size)
            for (t in 0 until frames / 2) for (o in 0 until c.outputs) {
                val index = t * c.outputs + o
                if (output[index] <= 0f) continue
                val error = dx[index]
                g[c.bias + o] += error
                for (k in 0 until c.kernel) {
                    val source = 2 * t + k - c.kernel / 2
                    if (source !in 0 until frames) continue
                    for (i in 0 until c.inputs) {
                        val p = c.offset + (o * c.inputs + i) * c.kernel + k
                        g[p] += error * input[source * c.inputs + i]
                        gradient[source * c.inputs + i] += error * w[p]
                    }
                }
            }
            dx = gradient
        }
    }

    fun save(file: AtomicFile, bytes: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
    }
}
