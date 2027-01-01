package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import com.openrunpod.protocol.PodProtocol
import kotlin.math.abs
import kotlin.math.roundToInt

/** Time-weighted integration of supported source samples into the fixed model grid. */
internal class ModelSampleAccumulator {
    val samples = ShortArray(6)
    var mask = 0
        private set
    private val sums = DoubleArray(6)
    private var coverage = 0.0
    val remainderSeconds get() = coverage / 416
    private var saturation = 0

    fun reset() {
        sums.fill(0.0)
        coverage = 0.0
        saturation = 0
        mask = 0
    }

    fun push(axes: ShortArray, offset: Int, dt: Double): Boolean {
        require(PodProtocol.supportsSourceInterval(dt)) { localized("800Hz대 IMU 입력이 필요합니다.", "IMU input must be 750–920 Hz.") }
        var remaining = dt * 416
        var completed = false
        while (remaining > 1e-9) {
            val weight = minOf(remaining, 1.0 - coverage)
            for (axis in 0 until 6) {
                val value = axes[offset + axis].toInt()
                sums[axis] += value * weight
                if (abs(value) >= PodProtocol.SATURATION_LSB) saturation = saturation or (1 shl axis)
            }
            remaining -= weight
            coverage += weight
            if (coverage >= 1.0 - 1e-9) {
                for (axis in 0 until 6) samples[axis] = (sums[axis] / coverage).roundToInt().toShort()
                mask = saturation
                completed = true
                sums.fill(0.0)
                saturation = 0
                coverage = 0.0
            }
        }
        return completed
    }
}
