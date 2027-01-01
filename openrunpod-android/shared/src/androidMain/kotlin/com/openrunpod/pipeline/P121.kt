package com.openrunpod.pipeline

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

internal class P121(bytes: ByteArray) {
    private val weights = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    init { require(weights.remaining() == 1117) }

    class Window(val samples: ShortArray, val edges: DoubleArray)
    class Buffer {
        private val samples = ShortArray(8192 * 6)
        private val durations = DoubleArray(8192)
        private var cursor = 0
        private var count = 0
        fun reset() { cursor = 0; count = 0 }
        fun push(axes: ShortArray, offset: Int, dt: Double) {
            axes.copyInto(samples, cursor * 6, offset, offset + 6)
            durations[cursor] = dt
            cursor = (cursor + 1) % durations.size
            count = min(count + 1, durations.size)
        }
        fun snapshot(remainder: Double): Window? {
            var n = 0
            var elapsed = 0.0
            while (n < count && elapsed < 8.0 + remainder - 1e-9) {
                elapsed += durations[(cursor - ++n + durations.size) % durations.size]
            }
            if (elapsed < 8.0 + remainder - 1e-9) return null
            val data = ShortArray(n * 6)
            val edges = DoubleArray(n + 1)
            edges[0] = 8.0 + remainder - elapsed
            for (i in 0 until n) {
                val slot = (cursor - n + i + durations.size) % durations.size
                samples.copyInto(data, i * 6, slot * 6, slot * 6 + 6)
                edges[i+1] = edges[i] + durations[slot]
            }
            return Window(data, edges)
        }
    }

    private fun layer(x: DoubleArray, start: Int, size: Int): DoubleArray =
        DoubleArray(size) { row ->
            var value = weights[start + size*x.size + row].toDouble()
            for (i in x.indices) value += weights[start + row*x.size + i] * x[i]
            value / (1 + exp(-value))
        }

    fun correct(base: Double, input: FloatArray, times: FloatArray, window: Window): Double {
        val edges = window.edges
        val centers = DoubleArray(edges.size-1) { (edges[it]+edges[it+1])/2 }
        val tokens = mutableListOf<DoubleArray>()
        fun sample(i: Int, axis: Int) = input[(i/416*12+axis)*416+i%416]
        for (slot in 1 until times.size step 2) {
            val support = times[slot].toInt()
            if (support < 80 || support > 3328 || support - times[slot-1] !in 179f..561f) continue
            val anchor = (support-79..support-13).maxBy { i ->
                (3..5).sumOf { axis -> (sample(i,axis)-sample(i-1,axis)).toDouble().pow(2) }
            }
            val start = (2*anchor+1-34-.5)/832
            val end = start + 128.0/832
            if (start+.5/832 < max(0.0,centers.first()) || end-.5/832 > min(8.0,centers.last())) continue
            val a = centers.indexOfFirst { it >= start+.5/832 } - 1
            val b = centers.indexOfLast { it <= end-.5/832 } + 2
            if (a < 0 || b > centers.size) continue
            val x = DoubleArray(46)
            var clipped = 0
            for (i in a until b) {
                var any = false
                for (axis in 0..5) if (abs(window.samples[i*6+axis].toInt()) >= 32760) {
                    x[40+axis] += 10.0/(b-a)
                    any = true
                }
                if (any) clipped++
            }
            if (clipped > .2*(b-a)) continue
            val left = edges.indexOfLast { it <= start }
            val right = edges.indexOfFirst { it >= end }
            if (left < 0 || right <= left) continue
            val hz = (right-left)/(edges[right]-edges[left])
            val radius = (32*hz/832).roundToInt()
            for ((band, freq) in intArrayOf(80,145,210,275,340).withIndex()) {
                val real = DoubleArray(2*radius+1)
                val imag = DoubleArray(real.size)
                val env = DoubleArray(real.size)
                for (k in real.indices) {
                    val angle = 2*PI*freq*(k-radius)/hz
                    env[k] = exp(-.5*(angle/5).pow(2))
                    real[k] = env[k]*cos(angle)
                    imag[k] = env[k]*sin(angle)
                }
                val dc = real.sum()/env.sum()
                for (k in real.indices) real[k] -= dc*env[k]
                val norm = real.indices.sumOf { real[it]*real[it]+imag[it]*imag[it] }
                for (i in left until right) {
                    for (axis in 0..5) {
                        var re = 0.0
                        var im = 0.0
                        for (j in max(left,i-radius) until min(right,i+radius+1)) {
                            val k = i-j+radius
                            val v = window.samples[6*j+axis].toDouble()
                            re += v*real[k]
                            im += v*imag[k]
                        }
                        val power = (re*re+im*im)/(norm*32768.0*32768.0)
                        for (bin in 0..3) {
                            val overlap = min(edges[i+1],start+(bin+1)/26.0)-max(edges[i],start+bin/26.0)
                            if (overlap > 0) x[axis/3*20+band*4+bin] += power*overlap*26
                        }
                    }
                }
            }
            for (i in 0 until 40) {
                x[i] = ((ln(x[i]+1e-9)-weights[i])/weights[40+i]).coerceIn(-6.0,6.0)*weights[80+i]
            }
            tokens.add(layer(x,120,12))
        }
        if (tokens.size < 2) return base
        val recent = tokens.takeLast(3)
        val context = DoubleArray(25)
        for (i in 0..11) {
            context[i] = tokens.sumOf { it[i] }/tokens.size
            context[i+12] = recent.sumOf { it[i] }/recent.size
        }
        context[24] = (base-10)/5
        val hidden = layer(context,684,16)
        return base + .5*tanh(weights[1116]+hidden.indices.sumOf { hidden[it]*weights[1100+it] })
    }
}
