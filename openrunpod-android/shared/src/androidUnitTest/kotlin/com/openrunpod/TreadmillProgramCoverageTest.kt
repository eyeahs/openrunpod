package com.openrunpod

import com.openrunpod.data.SessionSummary
import com.openrunpod.data.TrainingFoot
import com.openrunpod.pipeline.GradeCaptureRole
import com.openrunpod.pipeline.GradeReplayStage
import com.openrunpod.pipeline.basicGradeAllowed
import com.openrunpod.pipeline.compareGradeReplay
import com.openrunpod.pipeline.completedGradeCaptureSteps
import com.openrunpod.pipeline.gradeCapturePlanKey
import com.openrunpod.pipeline.gradeReferenceSpeed
import com.openrunpod.pipeline.gradeWarmupSteps
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.pipeline.basicWarmupCases
import com.openrunpod.pipeline.basicWarmupFinishSteps
import com.openrunpod.pipeline.orderTreadmillCases
import com.openrunpod.pipeline.treadmillProgramCases
import com.openrunpod.pipeline.treadmillProgramSeconds
import com.openrunpod.pipeline.treadmillWalkingStart
import com.openrunpod.pipeline.TreadmillCoverage
import com.openrunpod.pipeline.missingTreadmillCases
import com.openrunpod.pipeline.treadmillCoverage
import com.openrunpod.pipeline.treadmillRecordsOnDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TreadmillProgramCoverageTest {
    @Test
    fun basicProgramCoversAllSpeedAndGradeBandsWithinTheCap() {
        val steps = gradeWarmupSteps(treadmillProgramCases, emptyList(), 12.5, 9.0, emptyList(), false)
        val running = steps.filter { it.role != GradeCaptureRole.Walk }.map { it.target }
        assertTrue(running.any { it.speed > 6.5 && it.speed < 7 && it.grade in 5.0..6.0 })
        assertTrue(running.any { it.speed >= 9 && it.speed < 10 && it.grade in 3.0..4.0 })
        assertTrue(running.any { it.speed >= 12 && it.speed < 13 && it.grade in 0.0..2.0 })
        assertTrue(running.filter { it.speed in 12.0..<13.0 }.all { it.grade in 0.0..2.0 })
        assertTrue(running.filter { it.grade in 5.0..6.0 }.all { it.speed in 6.0..9.0 })
    }

    @Test
    fun gradeWarmupReservesTwoAnchorsAndSeparateEvaluationAtTheReferenceSpeed() {
        val stride = basicWarmupFinishSteps(14)
        for ((cap, preferred, optionalGrade) in listOf(
            Triple(10.0, 9.0, 4.0),
            Triple(8.3, 9.0, 4.0),
            Triple(11.3, 10.1, 3.0),
            Triple(13.8, 13.5, null),
        )) {
            val reference = requireNotNull(gradeReferenceSpeed(cap, preferred))
            val steps = gradeWarmupSteps(treadmillProgramCases, emptyList(), cap, reference, stride, true)
            val required = steps.filter { it.role != GradeCaptureRole.Walk && it.role != GradeCaptureRole.Comparison }
            assertEquals(listOfNotNull(0.0, 2.0, 1.0, optionalGrade, 0.0), required.map { it.target.grade })
            assertEquals(setOf(reference), required.map { it.target.speed }.toSet())
            assertEquals(GradeCaptureRole.EvalFlat, steps.last().role)
            assertTrue(steps.all { it.target.speed <= cap && basicGradeAllowed(it.target) })
            assertTrue(treadmillProgramSeconds(steps.map { it.target }, stride) <= 900)
        }
        assertEquals(null, gradeReferenceSpeed(6.5, 9.0))
        assertEquals(null, gradeReferenceSpeed(16.0, 14.0))
    }

    @Test
    fun resumingMatchesStageIdentityAndRejectsOutOfOrderRecords() {
        val steps = gradeWarmupSteps(treadmillProgramCases, emptyList(), 10.0, 9.0, emptyList(), false)
        val plan = gradeCapturePlanKey(steps, emptyList(), 0.0)
        fun record(index: Int, captureId: String = "100") = steps[index].let { step ->
            SessionSummary(
                "session-$index", 0, 0, listOf(step.target.speed), listOf(step.target.grade),
                hasRaw = true, replayed = false, isMlTraining = true, trainingFoot = TrainingFoot.Left,
                validationOnly = step.role?.isEvaluation == true, trainingSettingGradePct = step.target.grade,
                trainingWindows = 24, trainingGait = if (step.role == GradeCaptureRole.Walk) "걷기" else "달리기",
                gradeCaptureId = captureId, gradeCaptureRole = step.role?.key,
                gradeCaptureStepIndex = index, gradeCapturePlanKey = plan,
            )
        }
        val beforeFinalFlat = steps.indices.toList().dropLast(1).map { record(it) }
        val (id, completed) = completedGradeCaptureSteps(steps, beforeFinalFlat.reversed(), plan, TrainingFoot.Left)
        assertEquals("100", id)
        assertEquals(steps.lastIndex, completed.size)
        assertTrue(completed.any { it.gradeCaptureRole == "anchor_flat" })
        assertTrue(completed.none { it.gradeCaptureRole == "eval_flat" })
        val (_, invalid) = completedGradeCaptureSteps(steps, listOf(record(0), record(steps.lastIndex)), plan, TrainingFoot.Left)
        assertTrue(invalid.isEmpty())
        val (newId, restarted) = completedGradeCaptureSteps(steps, beforeFinalFlat + record(0, "200"), plan, TrainingFoot.Left)
        assertEquals("200", newId)
        assertEquals(1, restarted.size)
        assertTrue(completedGradeCaptureSteps(steps, beforeFinalFlat, plan, TrainingFoot.Right).second.isEmpty())
    }

    @Test
    fun twoPointReplayKeepsEvaluationOutOfTheFitAndRetainsNegativePredictions() {
        fun stage(role: GradeCaptureRole, setting: Double, prediction: Double) =
            GradeReplayStage(role.key, role, setting, List(8) { prediction })
        val flat = stage(GradeCaptureRole.AnchorFlat, 0.0, 0.4)
        val incline = stage(GradeCaptureRole.AnchorIncline, 2.0, 1.5)
        val result = compareGradeReplay(listOf(
            flat, incline,
            stage(GradeCaptureRole.EvalMid, 1.0, 0.95),
            stage(GradeCaptureRole.EvalFlat, 0.0, 0.3),
        ))
        assertEquals(2.0 / 1.1, result.gain, 1e-9)
        assertEquals(listOf("eval_mid", "eval_flat"), result.evaluations.map { it.sessionId })
        assertEquals(0.0, requireNotNull(result.evaluations[0].twoPointMae), 1e-9)
        assertEquals(0.2 / 1.1, requireNotNull(result.evaluations[1].twoPointMae), 1e-9)
        assertThrows(IllegalArgumentException::class.java) {
            compareGradeReplay(listOf(flat, stage(GradeCaptureRole.AnchorIncline, 2.0, 0.8)))
        }
    }

    @Test
    fun basicWarmupFitsTwelveSlotsAndRotatesHistoricallyCoveredCases() {
        val first = basicWarmupCases(treadmillProgramCases, emptyList(), speedCap = 10.0)
        assertEquals(12, treadmillWalkingStart.size + first.size)
        assertEquals(first.size, first.distinct().size)
        assertTrue(first.all { it.speed <= 10 && it !in treadmillWalkingStart })
        assertEquals(orderTreadmillCases(first), first)
        val history = first.map { TreadmillCoverage(it, 30) }
        val next = basicWarmupCases(treadmillProgramCases, history, speedCap = 12.0)
        val previouslyMissing = treadmillProgramCases - treadmillWalkingStart.toSet() - first.toSet()
        assertTrue(next.containsAll(previouslyMissing))
        assertEquals(10, next.size)
    }

    @Test
    fun decimalCapFiltersVariedTargetsAndRejectsInvalidCaps() {
        val candidates = listOf(RawSpeedCase(2.0, 10.3), RawSpeedCase(4.0, 10.4))
        assertEquals(candidates.take(1), basicWarmupCases(candidates, emptyList(), speedCap = 10.35))
        assertTrue(basicWarmupCases(candidates, emptyList(), speedCap = 5.9).isEmpty())
        assertTrue(basicWarmupCases(candidates, emptyList(), speedCap = Double.NaN).isEmpty())
        val higherCap = basicWarmupCases(treadmillProgramCases, emptyList(), speedCap = 13.4)
        assertEquals(basicWarmupCases(treadmillProgramCases, emptyList(), speedCap = 12.0), higherCap)
    }

    @Test
    fun stridesReserveTimeForPreparationAndRecoveryWithinFifteenMinutes() {
        val finish = basicWarmupFinishSteps(15)
        val steady = basicWarmupCases(treadmillProgramCases, emptyList(), speedCap = 10.0, finishSteps = finish)
        assertEquals(listOf(15.0, 6.0, 15.0, 6.0), finish.map { it.target.speed })
        assertEquals(listOf(true, false, true, false), finish.map { it.isStride })
        assertEquals(listOf(30, 30, 30, 30), finish.map { it.seconds })
        assertTrue(finish.all { it.target.grade == 0.0 })
        assertTrue(steady.all { it.speed <= 10.0 })
        assertTrue(treadmillProgramSeconds(treadmillWalkingStart + steady, finish) <= 900)
        assertTrue(treadmillProgramSeconds(steady, finish) <= 900)
        assertTrue(basicWarmupFinishSteps(null).isEmpty())
        assertTrue(basicWarmupFinishSteps(17).isEmpty())
    }

    @Test
    fun lowSpeedRunningSlotsRequireARunningLabel() {
        fun record(gait: String?) = SessionSummary(
            "20261203_120000_ml_2_6", 0, 0, listOf(6.0), emptyList(), hasRaw = true,
            replayed = false, isMlTraining = true, trainingWindows = 24, trainingGait = gait,
        )
        val coverage = treadmillCoverage(listOf(record(null), record("걷기"), record("달리기")), runningOnly = true)
        assertEquals(listOf(TreadmillCoverage(RawSpeedCase(2, 6), 24)), coverage)
    }

    @Test
    fun nearbyWalkAndRunWindowsSkipOnlyTheCorrespondingCompletedSteps() {
        val plan = basicWarmupCases(treadmillProgramCases, emptyList(), speedCap = 10.0)
        val walks = listOf(TreadmillCoverage(treadmillWalkingStart.first(), 24))
        val runs = listOf(TreadmillCoverage(plan.first().copy(speed = plan.first().speed + 0.4), 24))
        assertEquals(treadmillWalkingStart.drop(1), missingTreadmillCases(treadmillWalkingStart, walks))
        assertEquals(plan.drop(1), missingTreadmillCases(plan, runs))
    }

    @Test
    fun sufficientCoverageOnOneDayAllowsSameConditionOnNextDay() {
        val condition = RawSpeedCase(0, 8)
        val record = SessionSummary(
            "20261202_120000_ml_0_8", 0, 0, listOf(8.0), emptyList(),
            hasRaw = true, replayed = false, isMlTraining = true, trainingWindows = 24,
        )
        fun pending(day: String) = missingTreadmillCases(
            listOf(condition), treadmillCoverage(treadmillRecordsOnDate(listOf(record), day)),
        )

        assertEquals(emptyList<RawSpeedCase>(), pending("20261202"))
        assertEquals(listOf(condition), pending("20261203"))
    }

    @Test
    fun skipsSufficientNearbyCoverageAndPrioritizesSparseConditions() {
        val covered = RawSpeedCase(0, 6)
        val partial = RawSpeedCase(2, 8)
        val missing = RawSpeedCase(6, 12)
        val candidates = listOf(covered, partial, missing)
        val records = listOf(
            TreadmillCoverage(RawSpeedCase(0.3, 6.4), 20),
            TreadmillCoverage(covered, 4),
            TreadmillCoverage(partial, 8),
        )

        assertEquals(listOf(partial, missing), missingTreadmillCases(candidates, records))
        assertEquals(listOf(missing), missingTreadmillCases(candidates, records, limit = 1))
    }

    @Test
    fun coverageUsesSavedWindowsAndExcludesValidationRecords() {
        fun record(id: String, windows: Int, validation: Boolean = false) = SessionSummary(
            id, 0, 0, listOf(8.4), emptyList(), hasRaw = true, replayed = false,
            isMlTraining = true, validationOnly = validation, trainingSettingGradePct = 0.4,
            trainingWindows = windows,
        )
        val coverage = treadmillCoverage(listOf(
            record("20261202_120000_ml_0.4_8.44", 12),
            record("20261202_121000_ml_0.4_8.44", 30, validation = true),
            record("20261202_122000_ml_0.4_8.44", 0),
        ))
        assertEquals(listOf(TreadmillCoverage(RawSpeedCase(0.4, 8.44), 12)), coverage)
    }
}
