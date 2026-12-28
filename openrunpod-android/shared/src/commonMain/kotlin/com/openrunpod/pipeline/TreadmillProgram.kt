package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import com.openrunpod.data.SessionSummary
import com.openrunpod.data.TrainingFoot
import com.openrunpod.ml.MAX_EXERCISE_SPEED_KMH
import com.openrunpod.ml.RAW_PREPARE_MS
import com.openrunpod.ml.RAW_TRAINING_SECONDS
import com.openrunpod.ml.RawSpeedCase
import kotlin.math.abs
import kotlin.random.Random

internal const val PROGRAM_WARMUP_SECONDS = 60
private const val BASIC_WARMUP_SECONDS = 15 * 60
internal val basicWarmupSpeedRange = 6.0..MAX_EXERCISE_SPEED_KMH
internal val basicStrideSpeeds = 14..16
internal const val BASIC_STRIDE_SECONDS = 15
internal const val SUFFICIENT_TRAINING_WINDOWS = 24
private const val COVERAGE_RADIUS = 0.5
private const val COVERAGE_EPSILON = 1e-6
internal val treadmillWarmup = RawSpeedCase(0, 6)
internal val treadmillWalkingStart = listOf(treadmillWarmup, RawSpeedCase(1, 6))

internal fun treadmillProgramGait(case: RawSpeedCase, purpose: TreadmillCapture): TreadmillGait =
    if (purpose == TreadmillCapture.Training && (case in treadmillWalkingStart || case.speed < 6.0)) TreadmillGait.Walking
    else TreadmillGait.Running

internal data class TreadmillProgramProgress(
    val completed: Int,
    val total: Int,
    val warmupSeconds: Int? = null,
    val walkingStart: Boolean = false,
    val finishStep: TreadmillFinishStep? = null,
    val finishSeconds: Int? = null,
    val gradeRole: GradeCaptureRole? = null,
    val steps: List<TreadmillProgramStep> = emptyList(),
    val finishSteps: List<TreadmillFinishStep> = emptyList(),
    val previouslyCompleted: Int = 0,
    val restPreparing: Boolean = false,
)

internal data class TreadmillFinishStep(val target: RawSpeedCase, val seconds: Int, val isStride: Boolean)

internal fun basicWarmupFinishSteps(strideSpeed: Int?): List<TreadmillFinishStep> {
    if (strideSpeed == null || strideSpeed !in basicStrideSpeeds) return emptyList()
    val stride = TreadmillFinishStep(RawSpeedCase(0, strideSpeed), 2 * BASIC_STRIDE_SECONDS, isStride = true)
    val recovery = TreadmillFinishStep(treadmillWarmup, 30, isStride = false)
    return listOf(stride, recovery, stride, recovery)
}

internal fun treadmillProgramSeconds(cases: List<RawSpeedCase>, finishSteps: List<TreadmillFinishStep>): Int =
    if (cases.isEmpty()) 0 else cases.size * treadmillCaptureSeconds + finishSteps.sumOf { it.seconds } +
        if (cases.first() in treadmillWalkingStart) 0 else PROGRAM_WARMUP_SECONDS

private val treadmillCaptureSeconds = (RAW_PREPARE_MS / 1_000).toInt() + RAW_TRAINING_SECONDS

internal data class TreadmillCoverage(val case: RawSpeedCase, val windows: Int)

internal fun treadmillRecordsOnDate(records: List<SessionSummary>, archiveDate: String): List<SessionSummary> =
    records.filter { it.id.startsWith("${archiveDate}_") }

internal fun treadmillCoverage(records: List<SessionSummary>, runningOnly: Boolean = false): List<TreadmillCoverage> = records.mapNotNull { record ->
    if (!record.isMlTraining || !record.hasRaw || record.validationOnly || record.trainingWindows <= 0) return@mapNotNull null
    // Current archive names preserve speed precision beyond the rounded summary label.
    val condition = record.id.substringAfter("_ml_", "").split('_')
    val grade = record.trainingSettingGradePct ?: condition.firstOrNull()?.toDoubleOrNull() ?: return@mapNotNull null
    val speed = condition.getOrNull(1)?.toDoubleOrNull()
        ?: record.labelsKmh.singleOrNull() ?: return@mapNotNull null
    if (runningOnly && speed <= 6.5 && record.trainingGait != TreadmillGait.Running.title) return@mapNotNull null
    if (record.trainingGait == TreadmillGait.Walking.title && (runningOnly || speed > 6.5)) return@mapNotNull null
    RawSpeedCase.exercise(grade, speed)?.let { TreadmillCoverage(it, record.trainingWindows) }
}

private fun RawSpeedCase.near(other: RawSpeedCase): Boolean =
    abs(speed - other.speed) <= COVERAGE_RADIUS + COVERAGE_EPSILON &&
        abs(grade - other.grade) <= COVERAGE_RADIUS + COVERAGE_EPSILON

/** Choose a stable daily plan from earlier dates; today's captures only remove finished steps. */
internal fun basicWarmupCases(
    candidates: List<RawSpeedCase>,
    history: List<TreadmillCoverage>,
    speedCap: Double,
    finishSteps: List<TreadmillFinishStep> = emptyList(),
): List<RawSpeedCase> {
    if (speedCap !in basicWarmupSpeedRange) return emptyList()
    val available = candidates.distinct().filter { it !in treadmillWalkingStart && it.speed <= speedCap }
        .toMutableList()
    val slots = (BASIC_WARMUP_SECONDS - finishSteps.sumOf { it.seconds }) / treadmillCaptureSeconds -
        treadmillWalkingStart.size
    val windows = available.associateWith { candidate ->
        history.sumOf { if (candidate.near(it.case)) it.windows else 0 }
    }
    val selected = mutableListOf<RawSpeedCase>()
    while (selected.size < slots && available.isNotEmpty()) {
        val next = available.minWith(compareBy<RawSpeedCase>(
            { windows.getValue(it) },
            { candidate -> selected.count { abs(it.speed - candidate.speed) <= COVERAGE_RADIUS } +
                selected.count { abs(it.grade - candidate.grade) <= COVERAGE_RADIUS } },
            { it.speed + 0.35 * it.grade },
        ))
        selected.add(next)
        available.removeAll { it.near(next) }
    }
    return orderTreadmillCases(selected)
}

internal fun basicGradeAllowed(case: RawSpeedCase): Boolean = case.grade <= when {
    case.speed >= 14 -> 1
    case.speed >= 12 -> 2
    case.speed >= 10 -> 3
    case.speed in 6.0..9.0 -> 6
    else -> 4
}

internal enum class GradeCaptureRole(val key: String, private val ko: String, private val en: String) {
    Walk("walk", "걷기 웜업", "Walking warmup"),
    Comparison("comparison", "추가 경사 비교", "Additional grade comparison"),
    AnchorFlat("anchor_flat", "0% 보정 기준", "0% reference"),
    AnchorIncline("anchor_incline", "2% 보정 기준", "2% reference"),
    EvalMid("eval_mid", "1% 독립 검증", "1% validation"),
    EvalHigh("eval_high", "높은 경사 검증", "High-grade validation"),
    EvalFlat("eval_flat", "0% 독립 검증", "0% validation");

    val title get() = localized(ko, en)

    val isEvaluation get() = this == EvalMid || this == EvalHigh || this == EvalFlat
}

internal data class TreadmillProgramStep(
    val target: RawSpeedCase,
    val role: GradeCaptureRole? = null,
    val gradeStepIndex: Int? = null,
    val durationSeconds: Int? = null,
    val isStride: Boolean = false,
    val walkingOnly: Boolean = false,
)

internal data class GradeCaptureContext(
    val id: String,
    val planKey: String,
    val referenceSpeed: Double,
)

internal data class GradeCaptureStep(
    val capture: GradeCaptureContext,
    val index: Int,
    val role: GradeCaptureRole,
)

internal fun gradeReferenceSpeed(speedCap: Double?, preferred: Double?): Double? =
    if (speedCap == null || preferred == null || preferred !in basicWarmupSpeedRange) null
    else minOf(speedCap, preferred).takeIf { it > 6.5 && it < 14.0 }

internal fun gradeWarmupSteps(
    candidates: List<RawSpeedCase>,
    history: List<TreadmillCoverage>,
    speedCap: Double,
    referenceSpeed: Double,
    finishSteps: List<TreadmillFinishStep>,
    includeHigherGrade: Boolean,
    variation: ((RawSpeedCase) -> RawSpeedCase)? = null,
): List<TreadmillProgramStep> {
    require(gradeReferenceSpeed(speedCap, referenceSpeed) == referenceSpeed)
    val flat = RawSpeedCase(0.0, referenceSpeed)
    val reserved = mutableListOf(
        TreadmillProgramStep(flat, GradeCaptureRole.AnchorFlat),
        TreadmillProgramStep(flat.copy(grade = 2.0), GradeCaptureRole.AnchorIncline),
        TreadmillProgramStep(flat.copy(grade = 1.0), GradeCaptureRole.EvalMid),
    )
    if (includeHigherGrade) {
        val higher = listOf(4.0, 3.0).map { flat.copy(grade = it) }.firstOrNull(::basicGradeAllowed)
        if (higher != null) reserved += TreadmillProgramStep(higher, GradeCaptureRole.EvalHigh)
    }
    val walks = treadmillWalkingStart.map { TreadmillProgramStep(it, GradeCaptureRole.Walk) }
    val requiredBands = buildList {
        // One low-speed run also supplies the high-grade evaluation band.
        add(RawSpeedCase(5.5, minOf(speedCap, 6.8)))
        if (speedCap >= 9.0) add(RawSpeedCase(3.5, minOf(speedCap, 9.5)))
        else add(RawSpeedCase(3.5, minOf(speedCap, 8.0)))
        if (speedCap >= 12.0) add(RawSpeedCase(1.5, minOf(speedCap, 12.5)))
    }
    val fixedTargets = reserved.map { it.target } + requiredBands
    val available = (candidates + (7..12).flatMap { speed ->
        (0..4).map { grade -> RawSpeedCase(grade, speed) }
    }).distinct().map { variation?.invoke(it) ?: it }.filter { candidate ->
        basicGradeAllowed(candidate) && candidate.speed > 6.5 &&
            fixedTargets.none { candidate.near(it) }
    }
    val slots = (BASIC_WARMUP_SECONDS - finishSteps.sumOf { it.seconds }) / treadmillCaptureSeconds
    val extras = basicWarmupCases(available, history, speedCap, finishSteps)
        .take((slots - walks.size - reserved.size - requiredBands.size - 1).coerceAtLeast(0))
    val comparisons = orderTreadmillCases(requiredBands + extras)
        .map { TreadmillProgramStep(it, GradeCaptureRole.Comparison) }
    return (walks + reserved + comparisons + TreadmillProgramStep(flat, GradeCaptureRole.EvalFlat))
        .mapIndexed { index, step -> step.copy(gradeStepIndex = index) }
}

internal fun gradeCapturePlanKey(steps: List<TreadmillProgramStep>, finishSteps: List<TreadmillFinishStep>, deckOffset: Double) =
    steps.joinToString(",") { "${it.role?.key}:${it.target.key}" } +
        "|$deckOffset|" + finishSteps.joinToString(",") { "${it.target.key}:${it.seconds}" }

internal fun completedGradeCaptureSteps(
    steps: List<TreadmillProgramStep>,
    records: List<SessionSummary>,
    planKey: String,
    foot: TrainingFoot,
): Pair<String?, List<SessionSummary>> {
    val eligible = records.filter {
        it.isMlTraining && it.hasRaw && it.trainingWindows >= SUFFICIENT_TRAINING_WINDOWS &&
            it.trainingFoot == foot && it.gradeCapturePlanKey == planKey && it.gradeCaptureId != null
    }
    val captureId = eligible.mapNotNull { it.gradeCaptureId }.maxOrNull()
    val byIndex = eligible.filter { it.gradeCaptureId == captureId }.groupBy { it.gradeCaptureStepIndex }
    val completed = steps.map { step ->
        byIndex[step.gradeStepIndex]?.singleOrNull {
            it.gradeCaptureRole == step.role?.key && it.validationOnly == (step.role?.isEvaluation == true) &&
                it.trainingGait == (if (step.role == GradeCaptureRole.Walk) TreadmillGait.Walking else TreadmillGait.Running).title &&
                it.trainingSettingGradePct == step.target.grade
        }
    }.takeWhile { it != null }.filterNotNull()
    return if (completed.size == byIndex.size) captureId to completed else null to emptyList()
}

internal fun missingTreadmillCases(
    cases: List<RawSpeedCase>,
    coverage: List<TreadmillCoverage>,
    limit: Int = cases.size,
): List<RawSpeedCase> {
    fun samples(case: RawSpeedCase) = coverage.sumOf {
        if (it.case.near(case)) it.windows else 0
    }
    fun axisCoverage(case: RawSpeedCase) = coverage.sumOf {
        (if (abs(it.case.speed - case.speed) <= COVERAGE_RADIUS + COVERAGE_EPSILON) it.windows else 0) +
            (if (abs(it.case.grade - case.grade) <= COVERAGE_RADIUS + COVERAGE_EPSILON) it.windows else 0)
    }
    val pending = cases.distinct().map { it to samples(it) }.filter { it.second < SUFFICIENT_TRAINING_WINDOWS }
    return orderTreadmillCases(
        pending.sortedWith(compareBy({ it.second }, { axisCoverage(it.first) }))
            .take(limit).map { it.first },
    )
}

internal fun orderTreadmillCases(cases: List<RawSpeedCase>): List<RawSpeedCase> =
    cases.sortedWith(compareBy({ it.speed + 0.35 * it.grade }, { it.speed }, { it.grade }))


internal enum class TreadmillCapture { Training, Validation, Supplement }

internal enum class TreadmillGait(val title: String) { Walking("걷기"), Running("달리기") }

internal val treadmillProgramCases = treadmillGrid(2)
internal val treadmillShortCases = listOf(
    RawSpeedCase(0, 6), RawSpeedCase(6, 6),
    RawSpeedCase(4, 8), RawSpeedCase(2, 8),
    RawSpeedCase(2, 10), RawSpeedCase(4, 10),
    RawSpeedCase(6, 12), RawSpeedCase(0, 12),
)
internal val treadmillValidationCases = listOf(RawSpeedCase(1, 7), RawSpeedCase(3, 9), RawSpeedCase(5, 11))
internal val treadmillPrecisionCases = treadmillGrid(1).filterNot { it in treadmillProgramCases || it in treadmillValidationCases }

private fun treadmillGrid(step: Int) = (0..6 step step).flatMap { grade ->
    (6..12 step step).map { speed -> RawSpeedCase(grade, speed) }
}

private val jitterAnchors = setOf(
    RawSpeedCase(0, 8), RawSpeedCase(0, 10),
    RawSpeedCase(2, 8), RawSpeedCase(2, 10),
    RawSpeedCase(4, 8), RawSpeedCase(4, 10),
    RawSpeedCase(6, 8), RawSpeedCase(6, 10),
)

internal class TreadmillJitter(private val seed: Long) {
    fun comparisonCase(anchor: RawSpeedCase, speedCap: Double, varyGrade: Boolean): RawSpeedCase {
        val random = Random(seed xor anchor.key.hashCode().toLong())
        val offsets = listOf(-5, -4, -3, 3, 4, 5)
        val speeds = offsets.shuffled(random).map { anchor.speed + it / 10.0 }
        val grades = if (varyGrade) offsets.shuffled(random).map { anchor.grade + it / 10.0 }
            else listOf(anchor.grade)
        for (speed in speeds) {
            if (speed <= 6.5 || speed > speedCap) continue
            for (grade in grades) {
                val variant = RawSpeedCase(grade, speed)
                if (grade >= 0 && basicGradeAllowed(variant)) return variant
            }
        }
        return anchor
    }

    private val variants = Random(seed).let { random ->
        treadmillProgramCases.filter { it in jitterAnchors }.associateWith { anchor ->
            val speedOffset = random.nextInt(3, 6) * if (random.nextBoolean()) 1 else -1
            val gradeDirection = when (anchor.grade) {
                0.0 -> 1
                6.0 -> -1
                else -> if (random.nextBoolean()) 1 else -1
            }
            val gradeOffset = random.nextInt(3, 6) * gradeDirection
            val speed = (anchor.speed.toInt() * 10 + speedOffset) / 10.0
            val grade = (anchor.grade.toInt() * 10 + gradeOffset) / 10.0
            anchor.copy(speed = speed) to RawSpeedCase(grade, speed)
        }
    }

    fun casesFor(anchors: List<RawSpeedCase>, varyGrade: Boolean): List<RawSpeedCase> =
        anchors.map { anchor ->
            variants[anchor]?.let { if (varyGrade) it.second else it.first } ?: anchor
        }

    fun coversBasic(completed: Set<RawSpeedCase>): Boolean = treadmillProgramCases.all { anchor ->
        anchor in completed || variants[anchor]?.let { it.first in completed || it.second in completed } == true
    }

    fun isBasicCase(case: RawSpeedCase?): Boolean =
        case in treadmillProgramCases || variants.values.any { case == it.first || case == it.second }
}

internal data class TreadmillValidationResult(
    val case: RawSpeedCase,
    val baselineMae: Double?,
    val supplementedMae: Double?,
    val baselineCoverage: Double,
    val supplementedCoverage: Double?,
    val matchedMaeBefore: Double?,
    val matchedMaeAfter: Double?,
)

internal fun focusCases(results: List<TreadmillValidationResult>): List<RawSpeedCase> {
    val worst = results.filter { it.baselineMae != null }.maxByOrNull { it.baselineMae ?: 0.0 }?.case ?: return emptyList()
    return listOf(worst.copy(speed = worst.speed - 0.5), worst.copy(speed = worst.speed + 0.5))
}
