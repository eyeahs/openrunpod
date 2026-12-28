package com.openrunpod

import com.openrunpod.pipeline.TreadmillJitter
import com.openrunpod.pipeline.GradeCaptureRole
import com.openrunpod.pipeline.basicGradeAllowed
import com.openrunpod.pipeline.gradeWarmupSteps
import com.openrunpod.pipeline.treadmillProgramCases
import com.openrunpod.pipeline.treadmillShortCases
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TreadmillJitterTest {
    @Test
    fun basicPlanUsesDecimalComparisonTargetsAndRetainsCalibrationSteps() {
        val jitter = TreadmillJitter(1234)
        val steps = gradeWarmupSteps(treadmillProgramCases, emptyList(), 10.0, 7.0, emptyList(), true) {
            jitter.comparisonCase(it, 10.0, varyGrade = true)
        }
        val varied = steps.filter { it.role == GradeCaptureRole.Comparison }.map { it.target }
        assertTrue(varied.isNotEmpty())
        assertTrue(varied.all { it.speed % 1 != 0.0 && it.grade % 1 != 0.0 })
        assertTrue(varied.all { it.speed <= 10.0 && basicGradeAllowed(it) })
        assertEquals(0.0, steps.single { it.role == GradeCaptureRole.AnchorFlat }.target.grade, 0.0)
        assertEquals(2.0, steps.single { it.role == GradeCaptureRole.AnchorIncline }.target.grade, 0.0)
    }

    @Test
    fun keepsHalfTheAnchorsAndSharesVariationsAcrossPrograms() {
        val jitter = TreadmillJitter(1234)
        val basic = jitter.casesFor(treadmillProgramCases, varyGrade = true)
        val short = jitter.casesFor(treadmillShortCases, varyGrade = true)
        assertEquals(8, basic.zip(treadmillProgramCases).count { (actual, anchor) -> actual != anchor })
        assertEquals(4, short.zip(treadmillShortCases).count { (actual, anchor) -> actual != anchor })
        assertTrue(basic.containsAll(short))
        assertEquals(basic, TreadmillJitter(1234).casesFor(treadmillProgramCases, varyGrade = true))
        assertTrue(basic.all { it.grade in 0.0..6.0 && it.speed in 6.0..12.0 && jitter.isBasicCase(it) })
        assertTrue(jitter.coversBasic(basic.toSet()))
        assertFalse(jitter.coversBasic(short.toSet()))
    }

    @Test
    fun speedOnlyKeepsOriginalGradesAndMatchesFullVariationSpeeds() {
        val jitter = TreadmillJitter(1234)
        val basic = jitter.casesFor(treadmillProgramCases, varyGrade = true)
        val speedOnly = jitter.casesFor(treadmillProgramCases, varyGrade = false)
        assertEquals(basic.map { it.speed }, speedOnly.map { it.speed })
        assertEquals(treadmillProgramCases.map { it.grade }, speedOnly.map { it.grade })
        for ((actual, anchor) in speedOnly.zip(treadmillProgramCases)) {
            val delta = abs(actual.speed - anchor.speed)
            assertTrue(delta == 0.0 || delta in 0.299..0.501)
        }
        assertTrue(jitter.coversBasic(speedOnly.toSet()))
    }
}
