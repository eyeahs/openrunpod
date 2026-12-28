package com.openrunpod.ml

import kotlin.math.abs
import kotlin.math.sqrt

/** Standardized linear model: y = b + Σ w_i * (x_i - mean_i) / std_i */
class LinearModel(
    val mean: DoubleArray,
    val std: DoubleArray,
    val weights: DoubleArray,
    val intercept: Double,
) {
    /**
     * Clamp standardized features starting at clampFrom to ±zMax.
     * This limits the influence of a single auxiliary feature far outside the training range.
     */
    fun predict(
        x: DoubleArray,
        clampFrom: Int = Int.MAX_VALUE,
        zMax: Double = 4.0,
    ): Double {
        var y = intercept
        for (i in weights.indices) {
            var z = (x[i] - mean[i]) / std[i]
            if (i >= clampFrom) z = z.coerceIn(-zMax, zMax)
            y += weights[i] * z
        }
        return y
    }
}

object Ridge {
    /**
     * Closed-form ridge regression takes a few milliseconds on a phone for roughly ten features.
     * Apply lambda to standardized features after dividing the normal equations by n.
     */
    fun fit(
        x: List<DoubleArray>,
        y: DoubleArray,
        lambda: Double,
    ): LinearModel {
        require(x.isNotEmpty() && x.size == y.size)
        val n = x.size
        val d = x[0].size

        val scaling = FeatureStandardization.fit(x)
        val mean = scaling.mean
        val std = scaling.std
        val yMean = y.average()

        val a = Array(d) { DoubleArray(d) }
        val rhs = DoubleArray(d)
        val z = DoubleArray(d)
        for (r in 0 until n) {
            for (j in 0 until d) z[j] = (x[r][j] - mean[j]) / std[j]
            val yc = y[r] - yMean
            for (i in 0 until d) {
                rhs[i] += z[i] * yc
                for (j in 0 until d) a[i][j] += z[i] * z[j]
            }
        }
        for (i in 0 until d) {
            rhs[i] /= n
            for (j in 0 until d) a[i][j] /= n
            a[i][i] += lambda
        }
        return LinearModel(mean, std, solve(a, rhs), yMean)
    }

    /** Gaussian elimination with partial pivoting */
    fun solve(
        aIn: Array<DoubleArray>,
        bIn: DoubleArray,
    ): DoubleArray {
        val n = bIn.size
        val a = Array(n) { aIn[it].copyOf() }
        val b = bIn.copyOf()
        for (col in 0 until n) {
            var piv = col
            for (r in col + 1 until n) if (abs(a[r][col]) > abs(a[piv][col])) piv = r
            if (abs(a[piv][col]) < 1e-12) continue
            if (piv != col) {
                val t = a[piv]
                a[piv] = a[col]
                a[col] = t
                val tb = b[piv]
                b[piv] = b[col]
                b[col] = tb
            }
            for (r in col + 1 until n) {
                val f = a[r][col] / a[col][col]
                if (f == 0.0) continue
                for (c in col until n) a[r][c] -= f * a[col][c]
                b[r] -= f * b[col]
            }
        }
        val xOut = DoubleArray(n)
        for (r in n - 1 downTo 0) {
            if (abs(a[r][r]) < 1e-12) continue
            var s = b[r]
            for (c in r + 1 until n) s -= a[r][c] * xOut[c]
            xOut[r] = s / a[r][r]
        }
        return xOut
    }
}

internal class FeatureStandardization private constructor(val mean: DoubleArray, val std: DoubleArray) {
    fun normalizeClipped(input: DoubleArray, limit: Double) =
        DoubleArray(mean.size) { i -> ((input[i] - mean[i]) / std[i]).coerceIn(-limit, limit) }

    companion object {
        fun fit(rows: List<DoubleArray>): FeatureStandardization {
            val mean = DoubleArray(rows.first().size)
            for (row in rows) for (i in mean.indices) mean[i] += row[i]
            for (i in mean.indices) mean[i] /= rows.size

            val std = DoubleArray(mean.size)
            for (row in rows) {
                for (i in std.indices) {
                    val delta = row[i] - mean[i]
                    std[i] += delta * delta
                }
            }
            for (i in std.indices) std[i] = sqrt(std[i] / rows.size).let { if (it < 1e-9) 1.0 else it }
            return FeatureStandardization(mean, std)
        }
    }
}
