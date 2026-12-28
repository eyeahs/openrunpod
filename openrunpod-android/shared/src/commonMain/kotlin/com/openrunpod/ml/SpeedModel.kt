package com.openrunpod.ml

import com.openrunpod.platform.formatUs
import kotlin.math.roundToLong
import com.openrunpod.algo.Stride
import kotlin.math.abs

/** ML 입력 특징. 순서를 바꾸면 기존 모델과 호환되지 않으므로 VERSION을 올릴 것 */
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
     * 앞의 4개(속도·보폭 계열)는 학습 범위 밖으로 외삽되어야 하지만, 그 뒤의 보조 특징은 ±4σ로 자른다.
     * 예: 평지에서만 학습한 모델을 경사에서 쓰면 vert_m이 학습 분포의 수십 σ 밖으로 나가
     * 그 가중치(평지 데이터에서는 사실상 노이즈로 정해짐)가 속도를 크게 틀어지게 할 수 있다.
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
 * 학습 결과.
 * - 선형 보정: label ≈ a * zupt + b  (정적 분석의 개인 보정)
 * - ML: 걸음 특징 → 속도 릿지 회귀 (데이터가 충분할 때만)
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
        require(data.isNotEmpty()) { "라벨된 걸음이 없습니다" }
        val sessions = data.map { it.session }.distinct()
        val (a, b) = fitCalibration(data)
        val ml = fitMl(data)
        val report = buildReport(data, sessions, a, b, ml != null)
        return SpeedModel(a, b, ml, StrideFeatures.VERSION, nowMillis, data.size, sessions.size, report)
    }

    /** 속도 범위가 좁으면 절편을 추정할 수 없으므로 원점 통과 스케일만 맞춤 */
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

    /** 세션 하나씩 빼고 학습 → 뺀 세션으로 검증 (같은 세션 걸음끼리는 너무 비슷해서 랜덤 분할은 과대평가됨) */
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
            formatUs("학습 데이터: 세션 %d개, 걸음 %d개, 라벨 %.1f~%.1f km/h",
                sessions.size,
                data.size,
                labels.min(),
                labels.max(),
            ),
        )
        sb.appendLine(formatUs("선형 보정: label = %.4f × ZUPT %+.3f m/s", a, b))
        sb.appendLine(
            if (hasMl) {
                "ML: 릿지 회귀 (특징 ${StrideFeatures.NAMES.size}개)"
            } else {
                "ML: 데이터 부족으로 미학습 (걸음 ${MIN_ML_STRIDES}개 이상, 속도 2개 이상 필요)"
            },
        )

        if (sessions.size < 2) {
            sb.appendLine("교차검증: 세션이 2개 이상이어야 가능")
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
            // 같은 라벨(정속 구간)별 평균 속도로 비교: 실제로 보게 될 값은 평균 속도이므로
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
        sb.appendLine("교차검증 (세션 제외, 정속 구간 평균 속도 기준 절대오차)")
        sb.appendLine(fmtErr("  ZUPT 원본", errRaw))
        sb.appendLine(fmtErr("  ZUPT 보정", errCal))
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
            formatUs("%-10s: 평균 %.2f%%, 최대 %.2f%% (구간 %d개)", name, e.average(), e.max(), e.size)
        }
}
