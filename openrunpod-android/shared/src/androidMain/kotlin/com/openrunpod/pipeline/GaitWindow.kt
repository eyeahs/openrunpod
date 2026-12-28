package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import com.openrunpod.ml.MotionLabel

internal class GaitWindow {
    private val accumulator = ModelSampleAccumulator()
    private val ring = FloatArray(12 * SAMPLES)
    private var cursor = 0
    private var count = 0
    private var sinceOutput = 0

    fun reset() {
        accumulator.reset()
        cursor = 0
        count = 0
        sinceOutput = 0
    }

    fun push(axes: ShortArray, offset: Int, dt: Double): FloatArray? {
        if (!accumulator.push(axes, offset, dt)) return null
        for (axis in 0 until 6) {
            ring[axis * SAMPLES + cursor] = accumulator.samples[axis] / 32768f
            ring[(axis + 6) * SAMPLES + cursor] = if (accumulator.mask and (1 shl axis) != 0) 1f else 0f
        }
        cursor = (cursor + 1) % SAMPLES
        count = minOf(count + 1, SAMPLES)
        sinceOutput++
        if (count < SAMPLES || sinceOutput < 208) return null
        sinceOutput = 0
        val output = FloatArray(ring.size)
        for (axis in 0 until 12) {
            val start = axis * SAMPLES
            ring.copyInto(output, start, start + cursor, start + SAMPLES)
            ring.copyInto(output, start + SAMPLES - cursor, start, start + cursor)
        }
        return output
    }

    companion object {
        const val SAMPLES = 4 * 416
    }
}

internal class GaitDecision(private val supported: String) {
    private val labels = listOf(localized("걷기", "Walking"), localized("달리기", "Running"), localized("스텝밀", "Stepmill"))
    init {
        require(supported.length == 3 && supported.all { it == '0' || it == '1' } && '1' in supported)
    }

    val supportedTitles = labels.filterIndexed { index, _ -> supported[index] == '1' }.joinToString("·")
    private var windows = 0
    private var previous: Int? = null
    private var confirmed: Int? = null

    fun reset() {
        windows = 0
        previous = null
        confirmed = null
    }

    fun accept(probabilities: FloatArray) {
        windows = minOf(windows + 1, 2)
        val candidate = probabilities.indices.maxBy { probabilities[it] }
            .takeIf { probabilities[it] >= 0.70f && supported[it] == '1' }
        confirmed = candidate.takeIf { it == previous }
        previous = candidate
    }

    fun title(motion: MotionLabel?): String {
        if (motion == MotionLabel.Stationary) return localized("정지", "Stationary")
        if (windows < 2) return localized("판정 대기 중", "Classifying…")
        if (supported == "001") {
            return if (motion == MotionLabel.StairsUp && confirmed == 2) labels[2] else localized("판정 대기 중", "Classifying…")
        }
        val label = when {
            motion == MotionLabel.StairsUp && supported[2] == '0' -> if (supported[0] == '1') 0 else 1
            motion == MotionLabel.Walking && supported[0] == '0' -> 1
            motion == MotionLabel.Running && supported[1] == '0' -> 0
            else -> confirmed
        }
        return labels.getOrNull(label ?: -1) ?: localized("판정 대기 중", "Classifying…")
    }
}
