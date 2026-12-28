package com.openrunpod.ml

import com.openrunpod.ui.localized

import com.openrunpod.platform.formatUs
import kotlin.math.roundToLong
import com.openrunpod.algo.Stride
import kotlin.math.abs

/** Increment VERSION when changing feature order to avoid loading incompatible models. */
object StrideFeatures {
    const val VERSION = 1
    val NAMES =
        listOf(
            "zupt_mps",
            "zupt_sq",
            "stride_hz",
            "length_m",
            "vert_m",
            "peak_gyro",
            "resid_v",
            "low_gyro_frac",
            "peak_acc_g",
            "sat_frac",
        )

    /**
     * Allow extrapolation for the first four speed and stride features. Clamp auxiliary features to ±4σ.
     * For example, vert_m on an incline can lie tens of standard deviations outside level-only training data.
     * A coefficient fitted mostly to noise on level ground could then introduce a large speed error.
     */
    const val CLAMP_FROM = 4

    fun vector(s: Stride): DoubleArray {
        val v = s.zuptSpeed
        return doubleArrayOf(
            v,
            v * v,
            1.0 / s.timeSec,
            s.lengthM,
            s.vertM,
            s.peakGyro,
            s.residualV,
            s.lowGyroFrac,
            s.peakAccG,
            s.satFrac,
        )
    }
}

class LabeledStride(
    val session: String,
    val labelMps: Double,
    val stride: Stride,
)

/**
 * Training results.
 * - Personal linear correction for static analysis: label ≈ a * zupt + b
 * - ML speed regression on stride features when enough data is available
 */
class SpeedModel(
    val calibA: Double,
    val calibB: Double,
    val ml: LinearModel?,
    val featureVersion: Int,
    val trainedAtMillis: Long,
    val strideCount: Int,
    val sessionCount: Int,
    val report: String,
) {
    fun calibrated(s: Stride): Double = calibA * s.zuptSpeed + calibB

    fun predictMl(s: Stride): Double? = ml?.predict(StrideFeatures.vector(s), StrideFeatures.CLAMP_FROM)
}

object Trainer {
    const val MIN_ML_STRIDES = 200
    const val MIN_LABEL_RANGE_MPS = 0.3
    const val LAMBDA = 0.05

    fun train(
        data: List<LabeledStride>,
        nowMillis: Long,
    ): SpeedModel {
        require(data.isNotEmpty()) { localized("라벨된 걸음이 없습니다", "No labeled strides.") }
        val sessions = data.map { it.session }.distinct()
        val (a, b) = fitCalibration(data)
        val ml = fitMl(data)
        val report = buildReport(data, sessions, a, b, ml != null)
        return SpeedModel(a, b, ml, StrideFeatures.VERSION, nowMillis, data.size, sessions.size, report)
    }

    /** Fit only a scale through the origin when the speed range is too narrow to estimate an intercept. */
    fun fitCalibration(data: List<LabeledStride>): Pair<Double, Double> {
        val x = data.map { it.stride.zuptSpeed }
        val y = data.map { it.labelMps }
        val range = y.max() - y.min()
        if (range < MIN_LABEL_RANGE_MPS) {
            val a = x.zip(y).sumOf { it.first * it.second } / x.sumOf { it * it }
            return a to 0.0
        }
        val mx = x.average()
        val my = y.average()
        var sxy = 0.0
        var sxx = 0.0
        for (i in x.indices) {
            sxy += (x[i] - mx) * (y[i] - my)
            sxx += (x[i] - mx) * (x[i] - mx)
        }
        val a = sxy / sxx
        return a to (my - a * mx)
    }

    fun fitMl(data: List<LabeledStride>): LinearModel? {
        if (data.size < MIN_ML_STRIDES) return null
        val y = data.map { it.labelMps }
        if (y.max() - y.min() < MIN_LABEL_RANGE_MPS) return null
        return Ridge.fit(data.map { StrideFeatures.vector(it.stride) }, y.toDoubleArray(), LAMBDA)
    }

    /** Hold out one session at a time. Random splits overstate accuracy because strides within a session are similar. */
    private fun buildReport(
        data: List<LabeledStride>,
        sessions: List<String>,
        a: Double,
        b: Double,
        hasMl: Boolean,
    ): String {
        val sb = StringBuilder()
        val labels = data.map { it.labelMps * 3.6 }
        sb.appendLine(
            formatUs(localized("학습 데이터: 세션 %d개, 걸음 %d개, 라벨 %.1f~%.1f km/h", "Training data: %d sessions, %d strides, labels %.1f–%.1f km/h"),
                sessions.size,
                data.size,
                labels.min(),
                labels.max(),
            ),
        )
        sb.appendLine(formatUs(localized("선형 보정: label = %.4f × ZUPT %+.3f m/s", "Linear correction: label = %.4f × ZUPT %+.3f m/s"), a, b))
        sb.appendLine(
            if (hasMl) {
                localized("ML: 릿지 회귀 (특징 ${StrideFeatures.NAMES.size}개)", "ML: ridge regression (${StrideFeatures.NAMES.size} features)")
            } else {
                localized("ML: 데이터 부족으로 미학습 (걸음 ${MIN_ML_STRIDES}개 이상, 속도 2개 이상 필요)", "ML requires at least $MIN_ML_STRIDES strides and two speeds.")
            },
        )

        if (sessions.size < 2) {
            sb.appendLine(localized("교차검증: 세션이 2개 이상이어야 가능", "Cross-validation requires two or more sessions."))
            return sb.toString()
        }

        val errRaw = ArrayList<Double>()
        val errCal = ArrayList<Double>()
        val errMl = ArrayList<Double>()
        for (held in sessions) {
            val train = data.filter { it.session != held }
            val test = data.filter { it.session == held }
            if (train.isEmpty() || test.isEmpty()) continue
            val (ca, cb) = fitCalibration(train)
            val ml = fitMl(train)
            // Compare mean speeds for each constant-speed label to match the displayed averages.
            for ((_, seg) in test.groupBy { (it.labelMps * 100).roundToLong() }) {
                val label = seg.first().labelMps
                errRaw += pctErr(seg.map { it.stride.zuptSpeed }.average(), label)
                errCal += pctErr(seg.map { ca * it.stride.zuptSpeed + cb }.average(), label)
                if (ml != null) {
                    errMl +=
                        pctErr(seg.map { ml.predict(StrideFeatures.vector(it.stride), StrideFeatures.CLAMP_FROM) }.average(), label)
                }
            }
        }
        sb.appendLine(localized("교차검증 (세션 제외, 정속 구간 평균 속도 기준 절대오차)", "Leave-one-session-out validation (absolute error in mean steady speed)"))
        sb.appendLine(fmtErr(localized("  ZUPT 원본", "  Raw ZUPT"), errRaw))
        sb.appendLine(fmtErr(localized("  ZUPT 보정", "  Corrected ZUPT"), errCal))
        sb.appendLine(if (errMl.isEmpty()) "  ML        : -" else fmtErr("  ML", errMl))
        return sb.toString()
    }

    private fun pctErr(
        pred: Double,
        label: Double,
    ) = abs(pred - label) / label * 100

    private fun fmtErr(
        name: String,
        e: List<Double>,
    ): String =
        if (e.isEmpty()) {
            "$name: -"
        } else {
            formatUs(localized("%-10s: 평균 %.2f%%, 최대 %.2f%% (구간 %d개)", "%-10s: mean %.2f%%, max %.2f%% (%d intervals)"), name, e.average(), e.max(), e.size)
        }
}
