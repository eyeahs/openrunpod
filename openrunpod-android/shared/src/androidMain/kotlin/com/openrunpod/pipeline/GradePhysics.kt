package com.openrunpod.pipeline

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Kotlin port of experiments/grade_physics.py (E05 A–D physical event features).
 *
 * Input layout matches the [1, 8, 12, 416] ONNX tensor flattened in row-major order:
 * index = ((block * 12) + channel) * 416 + cell.
 * Channels 0..2 are gyro xyz / 32768, 3..5 are accel xyz / 32768,
 * 6..8 are gyro saturation masks, and 9..11 are accel saturation masks.
 */
internal object GradePhysics {
    const val BLOCK = 416
    const val STEPS = 8
    const val SAMPLES = BLOCK * STEPS // 3328
    const val CHANNELS = 12
    const val INPUT_SIZE = STEPS * CHANNELS * BLOCK
    const val FEATURE_SIZE = 52 // A(8) + B(12) + C(16) + D(16)

    const val GYRO_SCALE = 32768.0 * 0.070 * Math.PI / 180.0
    const val ACCEL_SCALE = 32768.0 * 0.000488
    private const val MIN_EVENTS = 3

    private val SCALE_SAMPLES = (0.035 * BLOCK).roundToInt() // 15
    private val STANCE_SAMPLES = (0.020 * BLOCK).roundToInt() // 8
    private val EDGE_SAMPLES = (0.065 * BLOCK).roundToInt() // 27
    private val RADIUS_SAMPLES = (0.205 * BLOCK).roundToInt() // 85
    private val PEAK_DISTANCE = (0.43 * BLOCK).roundToInt() // 179

    internal data class Support(val center: Int, val gyro: Double, val accel: Double, val contrast: Double)
    internal class Result(
        val features: FloatArray,
        val coverage: Float,
        val supports: List<Support> = emptyList(),
        val relaxed: List<Support> = emptyList(),
    )

    fun compute(input: FloatArray): Result {
        require(input.size == INPUT_SIZE) { "expected $INPUT_SIZE floats for [1,8,12,416]" }
        for (value in input) {
            if (!value.isFinite()) return Result(FloatArray(FEATURE_SIZE), 0f)
        }

        val gx = DoubleArray(SAMPLES)
        val gy = DoubleArray(SAMPLES)
        val gz = DoubleArray(SAMPLES)
        val ax = DoubleArray(SAMPLES)
        val ay = DoubleArray(SAMPLES)
        val az = DoubleArray(SAMPLES)
        val gyroValid = BooleanArray(SAMPLES)
        val accelValid = BooleanArray(SAMPLES)
        val gyroSq = DoubleArray(SAMPLES)
        val accelErr = DoubleArray(SAMPLES)
        val rawEnergy = DoubleArray(SAMPLES)

        for (t in 0 until SAMPLES) {
            val block = t / BLOCK
            val cell = t % BLOCK
            val base = block * CHANNELS * BLOCK + cell

            val g0 = input[base + 0 * BLOCK].toDouble() * GYRO_SCALE
            val g1 = input[base + 1 * BLOCK].toDouble() * GYRO_SCALE
            val g2 = input[base + 2 * BLOCK].toDouble() * GYRO_SCALE
            val a0 = input[base + 3 * BLOCK].toDouble() * ACCEL_SCALE
            val a1 = input[base + 4 * BLOCK].toDouble() * ACCEL_SCALE
            val a2 = input[base + 5 * BLOCK].toDouble() * ACCEL_SCALE

            gx[t] = g0; gy[t] = g1; gz[t] = g2
            ax[t] = a0; ay[t] = a1; az[t] = a2

            gyroValid[t] = input[base + 6 * BLOCK] == 0f &&
                input[base + 7 * BLOCK] == 0f &&
                input[base + 8 * BLOCK] == 0f
            accelValid[t] = input[base + 9 * BLOCK] == 0f &&
                input[base + 10 * BLOCK] == 0f &&
                input[base + 11 * BLOCK] == 0f

            val g2Sum = g0 * g0 + g1 * g1 + g2 * g2
            val aNorm = sqrt(a0 * a0 + a1 * a1 + a2 * a2)
            val aErr = (aNorm - 1.0) * (aNorm - 1.0)
            gyroSq[t] = g2Sum
            accelErr[t] = aErr
            rawEnergy[t] = g2Sum / 9.0 + aErr / 0.16
        }

        val smoothed = uniformFilter1dReflect(rawEnergy, SCALE_SAMPLES)
        val negEnergy = DoubleArray(SAMPLES) { -smoothed[it] }
        val candidates = findPeaks(negEnergy, PEAK_DISTANCE)

        val supports = ArrayList<Support>()
        val relaxed = ArrayList<Support>()
        val groupA = ArrayList<DoubleArray>()
        val groupB = ArrayList<DoubleArray>()
        val groupC = ArrayList<DoubleArray>()
        val groupD = ArrayList<DoubleArray>()

        for (center in candidates) {
            if (center < RADIUS_SAMPLES || center >= SAMPLES - RADIUS_SAMPLES) continue
            val supStart = center - STANCE_SAMPLES
            val supEnd = center + STANCE_SAMPLES + 1
            val befStart = center - RADIUS_SAMPLES
            val befEnd = center - EDGE_SAMPLES
            val aftStart = center + EDGE_SAMPLES + 1
            val aftEnd = center + RADIUS_SAMPLES + 1

            // P24's fallback uses the same energy minima, including clipped cells.
            fun rawRms(values: DoubleArray, from: Int, to: Int): Double {
                var sum = 0.0
                for (i in from until to) sum += values[i]
                return sqrt(sum / (to - from))
            }
            val g = rawRms(gyroSq, supStart, supEnd)
            val before = rawRms(gyroSq, befStart, befEnd)
            val after = rawRms(gyroSq, aftStart, aftEnd)
            relaxed.add(Support(center, g, rawRms(accelErr, supStart, supEnd),
                (before + after) / (2.0 * maxOf(g, 0.15))))

            val supGV = countValid(gyroValid, supStart, supEnd)
            val supAV = countValid(accelValid, supStart, supEnd)
            val befGV = countValid(gyroValid, befStart, befEnd)
            val befAV = countValid(accelValid, befStart, befEnd)
            val aftGV = countValid(gyroValid, aftStart, aftEnd)
            val aftAV = countValid(accelValid, aftStart, aftEnd)
            val supLen = supEnd - supStart
            val befLen = befEnd - befStart
            val aftLen = aftEnd - aftStart

            if (minOf(supGV, supAV) < 0.8 * supLen ||
                minOf(befGV, befAV) < 0.8 * befLen ||
                minOf(aftGV, aftAV) < 0.8 * aftLen
            ) continue

            val supportGyro = rms(gyroSq, gyroValid, supStart, supEnd, supGV)
            val supportAccel = rms(accelErr, accelValid, supStart, supEnd, supAV)
            val beforeGyro = rms(gyroSq, gyroValid, befStart, befEnd, befGV)
            val beforeAccel = rms(accelErr, accelValid, befStart, befEnd, befAV)
            val afterGyro = rms(gyroSq, gyroValid, aftStart, aftEnd, aftGV)
            val afterAccel = rms(accelErr, accelValid, aftStart, aftEnd, aftAV)

            if (supportGyro > 12.0 || supportAccel > 0.85 ||
                maxOf(beforeGyro, afterGyro) < maxOf(3.5, 1.4 * supportGyro)
            ) continue

            val gravX = meanValid(ax, accelValid, supStart, supEnd, supAV)
            val gravY = meanValid(ay, accelValid, supStart, supEnd, supAV)
            val gravZ = meanValid(az, accelValid, supStart, supEnd, supAV)
            val gravNorm = sqrt(gravX * gravX + gravY * gravY + gravZ * gravZ)
            if (gravNorm < 0.55 || gravNorm > 1.55) continue

            val ux = gravX / gravNorm
            val uy = gravY / gravNorm
            val uz = gravZ / gravNorm
            val pitch = atan2(uy, uz)

            val bx = meanValid(gx, gyroValid, supStart, supEnd, supGV)
            val by = meanValid(gy, gyroValid, supStart, supEnd, supGV)
            val bz = meanValid(gz, gyroValid, supStart, supEnd, supGV)

            val rotBefScale = befLen.toDouble() / BLOCK
            val r0x = (meanValid(gx, gyroValid, befStart, befEnd, befGV) - bx) * rotBefScale
            val r0y = (meanValid(gy, gyroValid, befStart, befEnd, befGV) - by) * rotBefScale
            val r0z = (meanValid(gz, gyroValid, befStart, befEnd, befGV) - bz) * rotBefScale

            val rotAftScale = aftLen.toDouble() / BLOCK
            val r1x = (meanValid(gx, gyroValid, aftStart, aftEnd, aftGV) - bx) * rotAftScale
            val r1y = (meanValid(gy, gyroValid, aftStart, aftEnd, aftGV) - by) * rotAftScale
            val r1z = (meanValid(gz, gyroValid, aftStart, aftEnd, aftGV) - bz) * rotAftScale

            val prBef = pitchRateRms(gx, gyroValid, befStart, befEnd, befGV, bx)
            val prAft = pitchRateRms(gx, gyroValid, aftStart, aftEnd, aftGV, bx)
            val r0Norm = sqrt(r0x * r0x + r0y * r0y + r0z * r0z)
            val r1Norm = sqrt(r1x * r1x + r1y * r1y + r1z * r1z)

            supports.add(Support(center, supportGyro, supportAccel,
                (beforeGyro + afterGyro) / (2.0 * maxOf(supportGyro, 0.15))))
            groupA.add(doubleArrayOf(ux, uy, uz, gravNorm))
            groupB.add(doubleArrayOf(sin(pitch), cos(pitch), -r0x, r1x, prBef, prAft))
            groupC.add(doubleArrayOf(r0x, r0y, r0z, r1x, r1y, r1z, r0Norm, r1Norm))
            groupD.add(
                doubleArrayOf(
                    supportGyro,
                    beforeGyro,
                    afterGyro,
                    supportAccel,
                    beforeAccel,
                    afterAccel,
                    (beforeGyro + afterGyro) / (2.0 * maxOf(supportGyro, 0.15)),
                    (beforeAccel + afterAccel) / (2.0 * maxOf(supportAccel, 0.03)),
                ),
            )
        }

        if (groupA.size < MIN_EVENTS) {
            return Result(FloatArray(FEATURE_SIZE), 0f, supports, relaxed)
        }

        val out = FloatArray(FEATURE_SIZE)
        var offset = 0
        offset = writeMedianAndIqr(groupA, 4, out, offset)
        offset = writeMedianAndIqr(groupB, 6, out, offset)
        offset = writeMedianAndIqr(groupC, 8, out, offset)
        writeMedianAndIqr(groupD, 8, out, offset)
        return Result(out, 1f, supports, relaxed)
    }

    private fun countValid(valid: BooleanArray, start: Int, end: Int): Int {
        var count = 0
        for (i in start until end) if (valid[i]) count++
        return count
    }

    private fun meanValid(values: DoubleArray, valid: BooleanArray, start: Int, end: Int, count: Int): Double {
        var sum = 0.0
        for (i in start until end) if (valid[i]) sum += values[i]
        return sum / count
    }

    private fun rms(sq: DoubleArray, valid: BooleanArray, start: Int, end: Int, count: Int): Double {
        var sum = 0.0
        for (i in start until end) if (valid[i]) sum += sq[i]
        return sqrt(sum / count)
    }

    private fun pitchRateRms(
        values: DoubleArray, valid: BooleanArray, start: Int, end: Int, count: Int, bias: Double,
    ): Double {
        var sum = 0.0
        for (i in start until end) {
            if (valid[i]) {
                val d = values[i] - bias
                sum += d * d
            }
        }
        return sqrt(sum / count)
    }

    private fun writeMedianAndIqr(events: List<DoubleArray>, cols: Int, out: FloatArray, offset: Int): Int {
        val column = DoubleArray(events.size)
        for (c in 0 until cols) {
            for (r in events.indices) column[r] = events[r][c]
            column.sort()
            val q25 = quantileLinear(column, 0.25)
            val q50 = quantileLinear(column, 0.50)
            val q75 = quantileLinear(column, 0.75)
            out[offset + c] = q50.toFloat()
            out[offset + cols + c] = (q75 - q25).toFloat()
        }
        return offset + cols * 2
    }

    internal fun quantileLinear(sorted: DoubleArray, q: Double): Double {
        if (sorted.size == 1) return sorted[0]
        val pos = q * (sorted.size - 1)
        val lo = pos.toInt()
        val hi = minOf(lo + 1, sorted.lastIndex)
        val frac = pos - lo
        return sorted[lo] + frac * (sorted[hi] - sorted[lo])
    }

    /** Matches scipy.ndimage.uniform_filter1d(x, size, mode='reflect', origin=0) for odd size. */
    internal fun uniformFilter1dReflect(x: DoubleArray, size: Int): DoubleArray {
        val n = x.size
        val half = size / 2
        val out = DoubleArray(n)
        val inv = 1.0 / size
        for (i in 0 until n) {
            var sum = 0.0
            for (k in -half..half) {
                var idx = i + k
                if (idx < 0) idx = -idx - 1
                else if (idx >= n) idx = 2 * n - 1 - idx
                // Handle size > 2*n defensively (not needed for 15 on 3328).
                if (idx < 0 || idx >= n) idx = reflectIndex(i + k, n)
                sum += x[idx]
            }
            out[i] = sum * inv
        }
        return out
    }

    private fun reflectIndex(index: Int, n: Int): Int {
        var idx = index
        val period = 2 * n
        idx = ((idx % period) + period) % period
        return if (idx >= n) period - 1 - idx else idx
    }

    /** Matches scipy.signal.find_peaks(x, distance=distance) for 1D arrays. */
    internal fun findPeaks(x: DoubleArray, distance: Int): IntArray {
        val raw = ArrayList<Int>()
        val n = x.size
        var i = 1
        while (i < n - 1) {
            if (x[i - 1] < x[i]) {
                var ahead = i + 1
                while (ahead < n - 1 && x[ahead] == x[i]) ahead++
                if (x[ahead] < x[i]) {
                    raw.add((i + ahead - 1) / 2)
                }
                i = ahead
            } else {
                i++
            }
        }
        if (raw.isEmpty() || distance <= 1) return raw.toIntArray()

        // Sort indices by priority ascending (stable mergesort), iterate backwards so ties pick larger index.
        val order = Array(raw.size) { it }
        order.sortWith { a, b ->
            val cmp = x[raw[a]].compareTo(x[raw[b]])
            if (cmp != 0) cmp else a.compareTo(b)
        }
        val keep = BooleanArray(raw.size) { true }
        for (pos in order.lastIndex downTo 0) {
            val idx = order[pos]
            if (!keep[idx]) continue
            val peak = raw[idx]
            var j = idx - 1
            while (j >= 0 && peak - raw[j] < distance) {
                keep[j] = false
                j--
            }
            j = idx + 1
            while (j < raw.size && raw[j] - peak < distance) {
                keep[j] = false
                j++
            }
        }
        val result = ArrayList<Int>()
        for (k in raw.indices) if (keep[k]) result.add(raw[k])
        return result.toIntArray()
    }
}
