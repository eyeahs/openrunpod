package com.openrunpod

import com.openrunpod.algo.ImuSample
import com.openrunpod.algo.Stride
import com.openrunpod.algo.StrideEstimator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

/** Offline adaptation of Wu et al. §2.1.2 with explicit timing and fusion parameters. */
internal object WuGaitEventReplay {
    data class Result(val contacts: List<IntRange>, val swings: Int, val crossings: Int, val strides: List<Stride>)

    fun evaluate(samples: List<ImuSample>, dt: Double, pitchSign: Double = 1.0): Result {
        if (samples.size < 3) return Result(emptyList(), 0, 0, emptyList())
        val pitch = lowPass(samples.map { it.gyro.x * pitchSign }, dt)
        val forward = lowPass(samples.map { it.acc.y }, dt)
        val vertical = lowPass(samples.map { it.acc.z }, dt)
        val mean = pitch.average()
        val threshold = sqrt(pitch.sumOf { (it - mean) * (it - mean) } / pitch.size)
        val swings = mutableListOf<Int>()
        for (i in 1 until pitch.lastIndex) {
            if (pitch[i] <= threshold || pitch[i] < pitch[i - 1] || pitch[i] <= pitch[i + 1]) continue
            if (swings.isEmpty() || (i - swings.last()) * dt >= 0.45) swings.add(i)
            else if (pitch[i] > pitch[swings.last()]) swings[swings.lastIndex] = i
        }
        var crossings = 0
        val contacts = swings.zipWithNext().mapNotNull { (start, end) ->
            val span = end - start
            if (span * dt > 1.6) return@mapNotNull null
            val rough = (start + 1..start + (span * 0.50).toInt()).minBy { pitch[it] }
            val radius = (span * 0.15).roundToInt()
            val window = maxOf(start + 1, rough - radius)..minOf(end - 2, rough + radius)
            val crossing = window.filter { pitch[it - 1] > 0 && pitch[it] <= 0 }
                .minByOrNull { abs(it - rough) } ?: return@mapNotNull null
            crossings++
            val braking = window.maxBy { abs(forward[it]) }
            val initial = (0.30 * crossing + 0.70 * braking).roundToInt()

            val toeStart = initial + (span * 0.12).roundToInt()
            val toeEnd = minOf(end - 2, initial + (span * 0.48).roundToInt())
            if (toeEnd < toeStart) return@mapNotNull null
            val toe = toeStart..toeEnd
            val rotational = toe.filter { i ->
                val before = pitch[i] - 2 * pitch[i - 1] + pitch[i - 2]
                val after = pitch[i + 1] - 2 * pitch[i] + pitch[i - 1]
                before * after <= 0
            }.maxByOrNull { pitch[it + 1] - pitch[it - 1] } ?: return@mapNotNull null
            val propulsion = toe.maxBy { vertical[it] }
            val terminal = ((rotational + propulsion) / 2.0).roundToInt()
            initial..terminal
        }
        val strides = StrideEstimator(StrideEstimator.Config(refineMidstance = true))
            .replayDetectedContacts(samples, dt, contacts)
        return Result(contacts, swings.size, crossings, strides)
    }

    // Fourth-order 6 Hz Butterworth as two second-order sections.
    private fun lowPass(input: List<Double>, dt: Double): DoubleArray {
        val k = tan(PI * 6 * dt)
        var signal = input.toDoubleArray()
        for (q in listOf(0.5411961001, 1.3065629649)) {
            val norm = 1 / (1 + k / q + k * k)
            val b = k * k * norm
            val a1 = 2 * (k * k - 1) * norm
            val a2 = (1 - k / q + k * k) * norm
            var x1 = signal[0]
            var x2 = x1
            var y1 = x1
            var y2 = x1
            signal = DoubleArray(signal.size) { i ->
                val x = signal[i]
                val y = b * (x + 2 * x1 + x2) - a1 * y1 - a2 * y2
                x2 = x1
                x1 = x
                y2 = y1
                y1 = y
                y
            }
        }
        return signal
    }
}
