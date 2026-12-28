package com.openrunpod.pipeline

import com.openrunpod.algo.Quat
import com.openrunpod.algo.Vec3
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/** P05's per-cycle input and its two window summaries, in the Python exporter order. */
internal class P05Features(
    val cycles: FloatArray,
    val quality: FloatArray,
    val context: FloatArray,
    val support: FloatArray = FloatArray(SUPPORT_SIZE),
    val first: FloatArray = FloatArray(18),
    val last: FloatArray = FloatArray(18),
    val trendCycles: FloatArray = FloatArray(WIDTH * CYCLE_SIZE),
    val times: FloatArray = FloatArray(WIDTH * 2),
) {
    companion object {
        const val WIDTH = 19
        const val CYCLE_SIZE = 13
        const val QUALITY_SIZE = 10
        const val CONTEXT_SIZE = 24
        const val SUPPORT_SIZE = 20
        const val EXTRA_SIZE = WIDTH * CYCLE_SIZE + QUALITY_SIZE + CONTEXT_SIZE + SUPPORT_SIZE
        private const val GRAVITY = 9.80665
        private const val DT = 1.0 / GradePhysics.BLOCK

        private fun cell(input: FloatArray, index: Int, axis: Int): Double =
            input[((index / GradePhysics.BLOCK) * GradePhysics.CHANNELS + axis) * GradePhysics.BLOCK +
                index % GradePhysics.BLOCK].toDouble()

        private fun saturated(input: FloatArray, index: Int, axis: Int): Boolean =
            (axis until axis + 3).any { cell(input, index, it) != 0.0 }

        private fun integrate(input: FloatArray, start: GradePhysics.Support, end: GradePhysics.Support): DoubleArray {
            val n = end.center - start.center
            val duration = n * DT
            var orientation = Quat.IDENTITY
            var gravity = Vec3.ZERO
            var gyroSat = 0
            var accelSat = 0
            val accel = Array(n) { i ->
                val at = start.center + i
                val omega = Vec3(cell(input, at, 0), cell(input, at, 1), cell(input, at, 2)) * GradePhysics.GYRO_SCALE
                val sample = Vec3(cell(input, at, 3), cell(input, at, 4), cell(input, at, 5)) *
                    (GradePhysics.ACCEL_SCALE * GRAVITY)
                val rotated = orientation.integrate(omega, DT / 2).rotate(sample)
                orientation = orientation.integrate(omega, DT)
                gravity += rotated
                if (saturated(input, at, 6)) gyroSat++
                if (saturated(input, at, 9)) accelSat++
                rotated
            }
            gravity *= 1.0 / n
            val velocities = Array(n + 1) { Vec3.ZERO }
            for (i in accel.indices) velocities[i + 1] = velocities[i] + (accel[i] - gravity) * DT
            val drift = velocities.last()
            var distance = Vec3.ZERO
            var peak = 0.0
            for (i in velocities.indices) {
                val corrected = velocities[i] - drift * (i.toDouble() / n)
                peak = maxOf(peak, corrected.norm())
                distance += corrected * (if (i == 0 || i == n) DT / 2 else DT)
            }
            val length = distance.norm()
            val turn = 2 * atan2(Vec3(orientation.x, orientation.y, orientation.z).norm(), abs(orientation.w))
            val endpoint = listOf(start.center, end.center).any { saturated(input, it, 6) || saturated(input, it, 9) }
            return doubleArrayOf(
                length, duration, 3.6 * length / duration, abs(gravity.norm() - GRAVITY) * duration,
                gravity.norm() / GRAVITY, peak, turn, gyroSat.toDouble() / n, accelSat.toDouble() / n,
                if (endpoint) 1.0 else 0.0, (start.gyro + end.gyro) / 2, (start.accel + end.accel) / 2,
                (start.contrast + end.contrast) / 2,
            )
        }

        private fun summary(input: FloatArray, start: Int): FloatArray {
            val duration = GradePhysics.BLOCK * 2
            val out = FloatArray(18)
            for (axis in 0 until 6) {
                var sum = 0.0
                var square = 0.0
                var masks = 0.0
                for (i in start until start + duration) {
                    val value = cell(input, i, axis)
                    sum += value
                    square += value * value
                    masks += cell(input, i, axis + 6)
                }
                val mean = sum / duration
                out[axis] = sqrt(square / duration).toFloat()
                out[axis + 6] = sqrt((square / duration - mean * mean).coerceAtLeast(0.0)).toFloat()
                out[axis + 12] = (masks / duration).toFloat()
            }
            return out
        }

        fun compute(input: FloatArray, grade: GradePhysics.Result): P05Features {
            require(input.size == GradePhysics.INPUT_SIZE && input.all(Float::isFinite))
            val cycles = FloatArray(WIDTH * CYCLE_SIZE)
            val quality = FloatArray(QUALITY_SIZE)
            val context = FloatArray(CONTEXT_SIZE)
            val original = grade.supports.zipWithNext { a, b -> integrate(input, a, b) }
            val support = FloatArray(SUPPORT_SIZE)
            val first = summary(input, 0)
            val last = summary(input, GradePhysics.SAMPLES - GradePhysics.BLOCK * 2)
            for (i in first.indices) support[i + 2] = abs(first[i] - last[i])
            // P66 retries after duration filtering. P24 counts all original cycles first.
            val valid = original.indices.filter { original[it][1] in .43..1.35 }
            val relaxed = if (valid.size < 2) grade.relaxed.zipWithNext().filter { (a, b) ->
                (b.center - a.center) * DT in .43..1.35
            } else emptyList()
            val retry = relaxed.map { (a, b) -> integrate(input, a, b) }
            val trendCycles = FloatArray(WIDTH * CYCLE_SIZE)
            val times = FloatArray(WIDTH * 2)
            fun record(i: Int, cycle: DoubleArray, a: GradePhysics.Support, b: GradePhysics.Support) {
                for (j in cycle.indices) trendCycles[i * CYCLE_SIZE + j] = cycle[j].toFloat()
                times[2 * i] = a.center.toFloat()
                times[2 * i + 1] = b.center.toFloat()
            }
            if (valid.size >= 2) valid.forEachIndexed { i, j ->
                record(i, original[j], grade.supports[j], grade.supports[j + 1])
            } else if (retry.size >= 2) relaxed.forEachIndexed { i, (a, b) ->
                record(i, retry[i], a, b)
            }
            val events = if (original.size >= 2) {
                support[0] = 1f
                val speeds = original.filter { it[1] in .43..1.35 }.map { it[2] }
                if (speeds.size >= 6) {
                    support[1] = (speeds.takeLast(3).sorted()[1] - speeds.take(3).sorted()[1]).toFloat()
                }
                original
            } else {
                if (retry.size >= 2) retry else original
            }
            require(events.size <= WIDTH)
            for ((i, cycle) in events.withIndex()) {
                for (j in cycle.indices) cycles[i * CYCLE_SIZE + j] = cycle[j].toFloat()
            }
            quality[0] = events.size.toFloat()
            context[18] = original.size.toFloat()
            if (events.size >= 2) {
                fun average(column: Int) = events.sumOf { it[column] }.div(events.size).toFloat()
                fun iqr(column: Int): Float {
                    val sorted = events.map { it[column] }.sorted().toDoubleArray()
                    return (GradePhysics.quantileLinear(sorted, .75) - GradePhysics.quantileLinear(sorted, .25)).toFloat()
                }
                quality[1] = iqr(2)
                quality[2] = iqr(1)
                for ((i, column) in listOf(3, 7, 8, 9, 10, 11, 12).withIndex()) quality[i + 3] = average(column)
                if (original.size >= 2) {
                    context[19] = average(1)
                    context[20] = quality[7]
                    context[21] = quality[8]
                    context[22] = quality[9]
                    context[23] = quality[3]
                }
            }
            for (axis in 0 until 6) {
                var sum = 0.0
                var squared = 0.0
                var masks = 0.0
                for (i in 0 until GradePhysics.SAMPLES) {
                    val sample = cell(input, i, axis)
                    sum += sample
                    squared += sample * sample
                    masks += cell(input, i, axis + 6)
                }
                val mean = sum / GradePhysics.SAMPLES
                context[axis] = mean.toFloat()
                context[axis + 6] = sqrt((squared / GradePhysics.SAMPLES - mean * mean).coerceAtLeast(0.0)).toFloat()
                context[axis + 12] = (masks / GradePhysics.SAMPLES).toFloat()
            }
            return P05Features(cycles, quality, context, support, first, last, trendCycles, times)
        }
    }
}

/** Per-stream context. Keep at most seven non-overlapping observations from the last 60 seconds. */
internal class P05Context(private val strideSeconds: Int = 1) {
    private data class Snapshot(val deadline: Long, val values: FloatArray)
    private val history = ArrayDeque<Snapshot>()

    init {
        require(strideSeconds == 1 || strideSeconds == 8)
    }

    fun reset() = history.clear()

    fun observe(features: P05Features, deadlineMs: Long? = null): P05Features {
        val previous = history.lastOrNull()?.deadline
        val nominal = strideSeconds * 1000L
        val deadline = if (deadlineMs == null || previous != null && deadlineMs <= previous) {
            (previous ?: 0L) + nominal
        } else deadlineMs
        val gapLimit = if (strideSeconds == 1) 1500 else 8100
        if (previous != null && deadline - previous > gapLimit) reset()
        while (history.isNotEmpty() && deadline - history.first().deadline > 52000) history.removeFirst()
        history.addLast(Snapshot(deadline, features.context))
        val context = FloatArray(P05Features.CONTEXT_SIZE)
        var count = 0
        var last = deadline + 7990
        for (index in history.lastIndex downTo 0) {
            val sample = history[index]
            if (last - sample.deadline < 7990) continue
            for (i in context.indices) context[i] += sample.values[i]
            last = sample.deadline
            if (++count == 7) break
        }
        for (i in context.indices) context[i] /= count.toFloat()
        return P05Features(features.cycles, features.quality, context, features.support, features.first, features.last,
            features.trendCycles, features.times)
    }
}
