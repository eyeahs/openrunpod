package com.openrunpod

import com.openrunpod.data.SessionSummary
import com.openrunpod.pipeline.adaptiveWarmup
import com.openrunpod.pipeline.adaptiveWarmupMinutes
import com.openrunpod.pipeline.maxRunningStrides
import com.openrunpod.pipeline.RunningProgramOptions
import com.openrunpod.pipeline.warmupObservations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveWarmupTest {
    @Test
    fun runningTargetAndStrideCountFitEveryProgramDuration() {
        assertEquals(90, RunningProgramOptions().targetTenths)
        for (minutes in adaptiveWarmupMinutes) {
            for (count in 0..maxRunningStrides(minutes)) {
                for (target in listOf(80, 90, 103, 119, 120)) {
                    for (strideSpeed in listOf(null, 60, 110, 132, 157)) {
                        val plan = adaptiveWarmup(
                            minutes, true, 42, emptyList(), strideSpeed,
                            targetSpeedTenths = target, strideCount = count,
                        )
                        assertEquals(minutes * 60, plan.sumOf { it.durationSeconds })
                        assertEquals(count, plan.count { it.isStride })
                        assertTrue(plan.all { it.durationSeconds in 30..120 })
                        assertTrue(plan.all { it.setting.speedTenths < 120 || it.setting.gradeTenths <= 5 })
                        assertTrue(plan.filter { it.setting.speedTenths <= 70 }.sumOf { it.durationSeconds } <= 360)
                        assertTrue(plan.zipWithNext().all { (before, after) ->
                            before.startSeconds + before.durationSeconds == after.startSeconds &&
                                (!before.isStride || !after.isStride && after.setting != before.setting)
                        })
                        val targetTime = plan.filter { !it.isStride && it.setting.speedTenths == target }
                            .sumOf { it.durationSeconds }
                        assertTrue(targetTime >= 90)
                        if (minutes == 50) {
                            val longest = plan.filterNot { it.isStride }.groupBy { it.setting.speedTenths }
                                .maxOf { (_, stages) -> stages.sumOf { it.durationSeconds } }
                            assertEquals(longest, targetTime)
                        }
                        assertTrue(plan.filter { it.isStride }.all {
                            it.durationSeconds == 30 && (strideSpeed == null || it.setting.speedTenths == strideSpeed)
                        })
                    }
                }
            }
        }
    }

    @Test
    fun walkingProgramsStayBelowFifteenMinutesAndUseWalkingSpeeds() {
        val durations = com.openrunpod.pipeline.walkingMinutes
        assertEquals(listOf(10, 12), durations)
        for (minutes in durations) {
            val plan = adaptiveWarmup(minutes, true, 42, emptyList(), walkingOnly = true)
            assertEquals(minutes * 60, plan.sumOf { it.durationSeconds })
            assertTrue(plan.all { it.setting.speedTenths in 30..59 })
            for ((before, after) in plan.zipWithNext()) {
                assertTrue((before.setting.speedTenths != after.setting.speedTenths) xor
                    (before.setting.gradeTenths != after.setting.gradeTenths))
            }
        }
    }

    @Test
    fun plansRespectTimingAndChangeOneSettingAtATime() {
        for (minutes in adaptiveWarmupMinutes) for (easy in listOf(false, true)) for (seed in 0 until 40) {
            val plan = adaptiveWarmup(minutes, easy, seed, emptyList())
            assertEquals(mapOf(20 to 22, 30 to 24, 40 to 27, 50 to 30)[minutes] ?: 19, plan.size)
            assertEquals(minutes * 60, plan.sumOf { it.durationSeconds })
            assertTrue(plan.filter { it.setting.speedTenths <= 70 }.sumOf { it.durationSeconds } <= 360)
            if (minutes >= 20) {
                val baseline = adaptiveWarmup(15, easy, seed, emptyList())
                assertTrue(plan.all { it.durationSeconds in 1..120 })
                assertTrue(plan.map { it.setting }.distinct().size > baseline.map { it.setting }.distinct().size)
                assertEquals(30, plan[plan.lastIndex - 1].durationSeconds)
            }
            if (minutes <= 15) assertEquals(plan[7].setting, plan[9].setting)
            for ((before, after) in plan.zipWithNext()) {
                assertEquals(before.startSeconds + before.durationSeconds, after.startSeconds)
                assertTrue((before.setting.speedTenths != after.setting.speedTenths) xor
                    (before.setting.gradeTenths != after.setting.gradeTenths))
            }
            assertTrue(plan.all { it.setting.gradeTenths <= 38 &&
                (it.setting.speedTenths < 120 || it.setting.gradeTenths <= 5) })
            assertTrue(plan[plan.lastIndex - 1].setting.speedTenths in (if (easy) 136..139 else 140..143))
        }
    }

    @Test
    fun walkingStagesAndCustomStrideRespectSpeedGradeAndDuration() {
        for (minutes in adaptiveWarmupMinutes) for (strideSpeed in listOf(60, 125, 132, 157, 190, 300)) {
            val plan = adaptiveWarmup(minutes, true, 42, emptyList(), strideSpeed)
            val walks = plan.takeWhile { it.setting.speedTenths <= 50 }
            assertTrue(walks.size >= 4)
            assertTrue(walks.all { it.setting.speedTenths in 30..50 && it.durationSeconds >= 30 })
            assertTrue(walks.map { it.setting.gradeTenths }.distinct().size >= 3)
            assertEquals(0, walks.first().setting.gradeTenths)
            val stride = plan[plan.lastIndex - 1]
            assertEquals(strideSpeed, stride.setting.speedTenths)
            assertTrue(stride.setting.gradeTenths in 0..10)
            assertEquals(30, stride.durationSeconds)
            assertEquals(minutes * 60, plan.sumOf { it.durationSeconds })
            assertTrue(plan.all { it.durationSeconds in 30..120 })
            assertTrue(plan.filter { it.setting.speedTenths <= 70 }.sumOf { it.durationSeconds } <= 360)
            assertTrue(plan.zipWithNext().all { (before, after) ->
                (before.setting.speedTenths != after.setting.speedTenths) xor
                    (before.setting.gradeTenths != after.setting.gradeTenths)
            })
        }
    }

    @Test
    fun savedWindowsInfluenceNextPlanAndValidationRecordsAreExcluded() {
        val initial = adaptiveWarmup(12, true, 24, emptyList())
        fun record(index: Int, validation: Boolean): SessionSummary {
            val setting = initial[index].setting
            val grade = setting.gradeTenths / 10.0
            val speed = setting.speedTenths / 10.0
            return SessionSummary("20261214_${index}_ml_${grade}_$speed", 0, 0, listOf(speed), listOf(grade),
                hasRaw = true, replayed = false, isMlTraining = true, validationOnly = validation, trainingWindows = 20)
        }
        val history = warmupObservations(initial.indices.map { record(it, false) } + record(0, true))
        assertEquals(19, history.size)
        assertEquals(40, history.first().usableSeconds)
        val next = adaptiveWarmup(12, true, 24, history)
        assertNotEquals(initial, next)
        assertEquals(next, adaptiveWarmup(12, true, 24, history))
    }
}
