package com.openrunpod.pipeline

import com.openrunpod.ui.MlCondition
import com.openrunpod.ui.MlCoverage
import com.openrunpod.ui.MlTrainingMode
import com.openrunpod.ui.localized
import java.time.temporal.ChronoUnit
import kotlin.random.Random

/** Derive both modes from the same approved rows without using validation records. */
internal class MlTrainingPlan(
    private val rows: List<PhoneTrainingData.Row>,
    private val excluded: Int,
    generalIssue: String?,
    recentCompatibilityIssue: String?,
) {
    private val latest = rows.maxOfOrNull { it.day }
    private val recent = if (latest == null) emptyList() else rows.filter { ChronoUnit.DAYS.between(it.day, latest) < 4 }

    val fullIssue = generalIssue ?: when {
        rows.none { it.gradeCovered } -> localized(
            "경사 학습에 필요한 유효 물리 특징이 없습니다.", "No valid physical features for grade training.",
        )
        rows.none { it.p05.support[0] == 1f } -> localized(
            "원래 검출기로 두 주기 이상이 확인된 학습창이 필요합니다.",
            "Full retraining needs a window with at least two cycles from the original detector.",
        )
        else -> null
    }
    val recentIssue = generalIssue ?: recentCompatibilityIssue

    fun select(mode: MlTrainingMode): List<PhoneTrainingData.Row> {
        val issue = if (mode == MlTrainingMode.Full) fullIssue else recentIssue
        require(issue == null) { checkNotNull(issue) }
        if (mode == MlTrainingMode.Full) return rows
        val recentSet = recent.toHashSet()
        return recent + rows.filter { it !in recentSet }.shuffled(Random(42)).take(recent.size)
    }

    fun coverage(): MlCoverage {
        val conditions = rows.groupingBy { it.speed to it.grade }.eachCount()
            .map { (pair, count) -> MlCondition(pair.first, pair.second, count) }
            .sortedWith(compareBy({ it.speed }, { it.grade }))
        return MlCoverage(rows.map { it.source }.distinct().size, rows.size, excluded, conditions,
            recent.size, fullIssue, recentIssue)
    }
}
