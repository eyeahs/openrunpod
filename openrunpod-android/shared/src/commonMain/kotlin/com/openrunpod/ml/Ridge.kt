package com.openrunpod.ml

import kotlin.math.abs
import kotlin.math.sqrt

/** 표준화 + 선형 결합 모델: y = b + Σ w_i * (x_i - mean_i) / std_i */
class LinearModel(
    val mean: DoubleArray,
    val std: DoubleArray,
    val weights: DoubleArray,
    val intercept: Double,
) {
    /**
     * clampFrom 이후의 특징은 표준화 값이 ±zMax를 넘지 않게 자른다.
     * 학습 때 본 범위를 크게 벗어난 보조 특징 하나가 예측을 망치는 것을 막는 용도.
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
     * 닫힌 해 릿지 회귀. 특징 수가 10개 남짓이라 폰에서도 수 ms 안에 끝난다.
     * lambda는 표준화된 특징 기준 (n으로 나눈 정규방정식에 더함).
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

    /** 부분 피벗 가우스 소거 */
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
