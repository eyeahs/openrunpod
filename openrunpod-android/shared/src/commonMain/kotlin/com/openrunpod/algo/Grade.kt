package com.openrunpod.algo

import kotlin.math.sqrt

/**
 * 경사 추정.
 * 걸음 하나의 변위는 벨트면 기준이므로, 경사 트레드밀에서는 앞으로 나아간 만큼 위로도 올라간다.
 *   추정 경사(%) = Σ수직 이동 ÷ Σ수평 이동 × 100
 * 걸음 하나씩은 노이즈가 커서 일정 시간(기본 30초) 동안의 합으로 계산한다.
 */
class GradeWindow(
    private val windowSec: Double = 30.0,
    private val minSec: Double = 8.0,
) {
    private class Item(
        val vert: Double,
        val horiz: Double,
        val time: Double,
    )

    private val items = ArrayDeque<Item>()

    fun add(s: Stride) {
        if (!GradeQuality.usable(s)) return
        items.addLast(Item(s.vertM, s.horizM, s.timeSec))
        // 합계를 더하고 빼며 유지하면 오래 달릴수록 반올림 오차가 쌓이므로 필요할 때 다시 더한다 (수십 개뿐)
        var t = items.sumOf { it.time }
        while (items.size > 1 && t - items.first().time >= windowSec) t -= items.removeFirst().time
    }

    fun clear() = items.clear()

    private val time: Double get() = items.sumOf { it.time }

    /** 추정 경사(%). 데이터가 minSec보다 적으면 null */
    val rawPct: Double? get() {
        val h = items.sumOf { it.horiz }
        return if (time < minSec || h <= 0) null else items.sumOf { it.vert } / h * 100
    }

    /** 창 평균의 표준오차(%p): 걸음 간 흩어짐으로 본 표시값의 흔들림 */
    val sePct: Double? get() {
        val n = items.size
        val h = items.sumOf { it.horiz }
        if (n < 5 || h <= 0) return null
        val r = items.sumOf { it.vert } / h
        return sqrt(
            items.sumOf {
                val e = it.vert - r * it.horiz
                e * e
            } / (n - 1) / n,
        ) / (h / n) * 100
    }

}

object GradeQuality {
    /** 포화된 걸음은 가속도가 잘려서 적분이 틀어짐 → 경사 계산에서 제외 */
    const val MAX_SAT_FRAC = 0.01

    fun usable(s: Stride) = s.satFrac <= MAX_SAT_FRAC && s.horizM > 0.1
}
