package com.openrunpod.pipeline

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.InputStream
import java.util.zip.CRC32
import kotlin.math.*


/** Quantized matrices are unpacked once. Arithmetic and streaming state stay FP32. */
internal class E22Network(input: InputStream) {
    private val tensors = mutableMapOf<String, FloatArray>()

    init {
        val bytes = input.buffered().use { source ->
            val buffer = ByteArray(256 * 1024)
            var used = 0
            while (used < buffer.size) {
                val n = source.read(buffer, used, buffer.size - used)
                if (n < 0) break
                used += n
            }
            require(used in 16 until buffer.size)
            buffer.copyOf(used)
        }
        val crc = CRC32().apply { update(bytes, 0, bytes.size - 4) }
        val data = DataInputStream(ByteArrayInputStream(bytes))
        require(ByteArray(8).also(data::readFully).decodeToString() == "ORPE2201")
        val count = data.readInt()
        require(count in 1..100)
        repeat(count) {
            val key = data.readUTF()
            val bits = data.readUnsignedByte()
            val rows = data.readInt()
            val cols = data.readInt()
            require(rows in 1..512 && cols in 1..512 && rows * cols <= 16384)
            val values = when (bits) {
                32 -> FloatArray(rows * cols) { data.readFloat() }
                16 -> FloatArray(rows * cols) { half(data.readUnsignedShort()) }
                8 -> {
                    val scales = FloatArray(rows) { data.readFloat() }
                    FloatArray(rows * cols) { data.readByte() * scales[it / cols] }
                }
                else -> error("Unsupported tensor format")
            }
            require(values.all { it.isFinite() } && tensors.put(key, values) == null)
        }
        require(data.readInt() == crc.value.toInt() && data.available() == 0)
    }

    private fun half(h: Int): Float {
        val sign = if (h < 32768) 1f else -1f
        val e = (h shr 10) and 31
        require(e != 31)
        val fraction = h and 1023
        return sign * if (e == 0) fraction / 16777216f else Math.scalb(1f + fraction / 1024f, e - 15)
    }

    private fun weight(key: String) = tensors.getValue(key)

    private fun dense(key: String, x: FloatArray, suffix: String = ""): FloatArray {
        val w = weight("$key.weight$suffix")
        val b = weight("$key.bias$suffix")
        require(w.size == x.size * b.size)
        return FloatArray(b.size) { i ->
            var sum = b[i]
            for (j in x.indices) sum += w[i * x.size + j] * x[j]
            sum
        }
    }

    private fun conv(key: String, x: Array<FloatArray>, width: Int, stride: Int, pad: Int): Array<FloatArray> {
        val w = weight("$key.weight")
        val b = weight("$key.bias")
        val length = (x[0].size + 2 * pad - width) / stride + 1
        return Array(b.size) { out ->
            FloatArray(length) { pos ->
                val start = pos * stride - pad
                var sum = b[out]
                val lo = max(0, -start)
                val hi = min(width, x[0].size - start)
                for (channel in x.indices) {
                    val offset = (out * x.size + channel) * width
                    for (k in lo until hi) sum += x[channel][start + k] * w[offset + k]
                }
                max(0f, sum)
            }
        }
    }

    fun encode(block: Array<FloatArray>): FloatArray {
        val stem = conv("imu.stem.0", block, 8, 8, 0)
        val pooled = FloatArray(96)
        for ((i, kernel) in intArrayOf(3, 7, 15).withIndex()) {
            val channels = conv("imu.scales.$i", stem, kernel, 2, kernel / 2)
            for (j in channels.indices) {
                pooled[i * 12 + j] = channels[j].average().toFloat()
                pooled[36 + i * 12 + j] = channels[j].max()
            }
        }
        for (axis in 0..5) {
            val x = block[axis].copyOf()
            var n = x.size
            repeat(4) { level ->
                n /= 2
                var power = 0f
                for (k in 0 until n) {
                    val a = x[2*k]
                    val b = x[2*k+1]
                    val d = (a-b) * 0.70710677f
                    power += d*d
                    x[k] = (a+b) * 0.70710677f
                }
                pooled[72 + level*6 + axis] = ln1p(power/n)
            }
        }
        val z = dense("imu.projection.0", pooled)
        val mean = z.average()
        val sd = sqrt(z.sumOf { (it-mean)*(it-mean) } / z.size + 1e-5)
        val w = weight("imu.projection.1.weight")
        val b = weight("imu.projection.1.bias")
        return FloatArray(z.size) { ((z[it]-mean)/sd*w[it]+b[it]).toFloat() }
    }

    private fun sigmoid(x: Float) = 1f / (1f + exp(-x))

    private fun gru(key: String, x: FloatArray, h: FloatArray) {
        val a = dense(key, x, "_ih_l0")
        val b = dense(key, h, "_hh_l0")
        val n = h.size
        for (i in h.indices) {
            val r = sigmoid(a[i]+b[i])
            val z = sigmoid(a[n+i]+b[n+i])
            val candidate = tanh(a[2*n+i] + r*b[2*n+i])
            h[i] = candidate + z*(h[i]-candidate)
        }
    }

    private fun memory(blocks: Array<FloatArray>): FloatArray {
        val fast = FloatArray(48)
        val slow = FloatArray(24)
        val state = FloatArray(72)
        var scale = 0f
        for ((i, x) in blocks.withIndex()) {
            val predicted = dense("imu.future", state)
            var error = 0f
            for (k in x.indices) {
                val d = predicted[k]-x[k]
                error += d*d
            }
            error /= x.size
            val gate = if (i < 2) .5f else sigmoid((error-scale)/max(scale,.0001f))
            if (i == 1) scale = error
            if (i >= 2) scale += .125f*(error-scale)
            gru("imu.recurrent", x, fast)
            gru("imu.slow_recurrent", x, slow)
            for (j in fast.indices) state[j] = 2*gate*fast[j]
            for (j in slow.indices) state[j+48] = 2*(1-gate)*slow[j]
        }
        return state
    }

    private fun normalize(key: String, x: FloatArray): FloatArray {
        val center = weight("$key.center")
        val scale = weight("$key.scale")
        return FloatArray(x.size) { ((x[it]-center[it])/scale[it]).coerceIn(-5f,5f) }
    }

    private fun hidden(key: String, x: FloatArray) = dense(key, x).apply {
        for (i in indices) this[i] = tanh(this[i])
    }

    fun estimate(blocks: Array<FloatArray>, phase: E22Phase): FloatArray {
        val state = memory(blocks)
        val raw = dense("imu.distribution", state)
        val valid = phase.count >= 3
        val summary = if (valid) normalize("physics", phase.summary) else FloatArray(52)
        val features = state + summary + ((raw[0]-10f)/4f)
        val base = raw[1] + dense("abs.common.residual", hidden("abs.common.hidden", features))[0]
        if (!valid) return floatArrayOf(raw[0], base)
        var latent = state
        val grades = floatArrayOf(base,0f,0f,0f)
        var disagreement = 0f
        for ((i, key) in arrayOf("raw","E20-A","E20-B").withIndex()) {
            val x = normalize(key,phase.views[i])
            val z = hidden("$key.encoder.2",hidden("$key.encoder.0",x))
            grades[i+1] = 2f + dense("$key.grade",z)[0]
            disagreement += abs(grades[i+1]-base)/3f
            latent += z
        }
        val quality = floatArrayOf(min(12,phase.count)/12f, phase.clip, disagreement)
        val logits = dense("mix.net.2", hidden("mix.net.0",latent+quality))
        val top = logits.max()
        var total = 0f
        var mixed = 0f
        for (i in logits.indices) {
            val w = exp(logits[i]-top)
            mixed += w*grades[i]
            total += w
        }
        val trust = ((phase.count-2)/4f).coerceIn(0f,1f)
        return floatArrayOf(raw[0], base + trust*(mixed/total-base))
    }
}
