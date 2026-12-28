package com.openrunpod

import com.openrunpod.data.IntervalsRunResult
import com.openrunpod.data.IntervalsWeek
import com.openrunpod.data.calendarEntries
import com.openrunpod.intervals.IntervalsRun
import com.openrunpod.intervals.RunReading
import com.openrunpod.intervals.overlay.runningOverlayContent
import com.openrunpod.intervals.ui.TrainingSportType
import com.openrunpod.intervals.ui.WorkoutGraphUnit
import com.openrunpod.intervals.ui.toWorkoutGraphBlocks
import com.openrunpod.intervals.ui.trainingRows
import com.openrunpod.intervals.ui.workoutGraphBlocks
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IntervalsPresentationTest {
    @Test
    fun descriptionTargetsDriveSpeedGraphAcrossIntervalsGymStyleRepeatGroups() {
        val plan = plans(
            """
            {"id":42,"type":"Run","name":"Treadmill repeats","start_date_local":"2026-11-23",
             "description":"- 1m (8 km/h · 1%)\n\n2x\n- 2m (12 km/h · 6%)\n- 1m (9 km/h · 2%)",
             "workout_doc":{"steps":[{"duration":60,"grade":{"value":1,"units":"%"}},
             {"reps":2,"steps":[{"duration":120,"grade":{"value":6,"units":"%"}},
             {"duration":60,"grade":{"value":2,"units":"%"}}]}]}}
            """,
        ).single()
        val bars = plan.workoutGraphBlocks().toWorkoutGraphBlocks(TrainingSportType.RUNNING)
        assertEquals(listOf(8f, 12f, 9f, 12f, 9f), bars.map { it.value })
        assertTrue(bars.all { it.unit == WorkoutGraphUnit.SpeedKmh && it.hasTarget })
    }

    @Test
    fun resolvedAndSingleNumericPacesBecomeSpeedAndInclineOnlyIsLeftWithoutATarget() {
        val plan = plans(
            """
            {"id":43,"type":"Run","start_date_local":"2026-11-23",
              "workout_doc":{"threshold_pace":3.0,"steps":[
              {"duration":60,"pace":{"value":90,"units":"%pace"},"_pace":{"value":2.5}},
              {"duration":60,"_pace":{"start":3.0,"end":4.0,"units":"m/s"}},
              {"duration":60,"pace":{"value":400,"units":"secs/km"}},
              {"duration":60,"pace":{"value":100,"units":"%pace"}},
              {"duration":60,"grade":{"value":5,"units":"%"}}]}}
            """,
        ).single()
        val bars = plan.workoutGraphBlocks().toWorkoutGraphBlocks(TrainingSportType.RUNNING)
        assertEquals(listOf(9f, 12.6f, 9f, 10.8f), bars.dropLast(1).map { it.value })
        assertEquals(WorkoutGraphUnit.SpeedKmh, bars.last().unit)
        assertFalse(bars.last().hasTarget)
    }

    @Test
    fun completedCardKeepsItsPlanGraphAndDoesNotDuplicateTheUploadedLocalRun() {
        val plan = plans(
            """{"id":42,"name":"Plan","type":"Run","start_date_local":"2026-11-23T08:00","workout_doc":{"steps":[{"duration":60,"pace":{"value":360,"units":"secs/km"}}]}}""",
        ).single()
        val activities = JSONArray(
            """[{"id":"i100","name":"Plan","type":"Run","start_date_local":"2026-11-23T08:01"},
                {"id":"i101","type":"Run","start_date_local":"2026-11-23T08:02","paired_event_id":42,
                 "external_id":"openrunpod-interval-local","icu_training_load":17}]""",
        ).calendarEntries(planned = false)
        val saved = IntervalsRunResult("local", "42", "Plan", "2026-11-23", 60_000, 170.0, true, canUpload = true)
        val rows = IntervalsWeek("2026-11-23", "2026-11-29", listOf(plan) + activities).trainingRows(listOf(saved))
        assertEquals(listOf("i100", "i101"), rows.map { it.entry.id })
        assertEquals("42", rows.last().plan?.id)
        assertEquals(17, rows.last().entry.trainingLoad)
        assertEquals(10f, rows.last().graphWorkout.workoutGraphBlocks().toWorkoutGraphBlocks(TrainingSportType.RUNNING).single().value)
    }

    @Test
    fun cyclingPlanGetsItsOwnInlineGraph() {
        val ride = plans(
            """{"id":12,"type":"Ride","start_date_local":"2026-11-23","workout_doc":{"steps":[{"duration":60,"power":{"value":240,"units":"w"}}]}}""",
        ).single()
        val chart = ride.workoutGraphBlocks().toWorkoutGraphBlocks(TrainingSportType.CYCLING).single()
        assertEquals(WorkoutGraphUnit.Watts, chart.unit)
        assertEquals(240f, chart.value)
    }

    @Test
    fun overlayUsesWarmupThenRunningTargetsAndDistanceWithoutATimeWarning() {
        val plan = plans(
            """
            {"id":42,"type":"Run","start_date_local":"2026-11-23",
             "workout_doc":{"steps":[{"distance":100,"duration":5,"pace":{"value":360,"units":"secs/km"},"grade":{"value":6,"units":"%"}}]}}
            """,
        ).single()
        val run = IntervalsRun("run", "athlete", plan, 0, 0, warmingUp = true)
        run.advance(5_000, RunReading())
        val warmup = runningOverlayContent(run.progress(), null)
        assertEquals("Warmup skip", warmup.action)
        assertEquals("00:05", warmup.timeText)
        run.beginBlocks(5_000, 5_000, RunReading())
        val running = runningOverlayContent(run.progress(), plan.workoutGraphBlocks().single())
        assertEquals("저장", running.action)
        assertEquals("100 m", running.timeText)
        assertTrue(running.details.contains("10km/h"))
        assertTrue(running.details.contains("6%"))
        assertFalse(running.urgent)
    }

    @Test
    fun localIntervalOverlayShowsCurrentPhaseAndEndsWithSaveChoiceAction() {
        val plan = plans(
            """{"id":42,"type":"Run","start_date_local":"2026-11-23","workout_doc":{"steps":[{"duration":60}]}}""",
        ).single().let { workout ->
            workout.copy(localInterval = true, steps = listOf(workout.steps.single().copy(title = "쿨다운")))
        }
        val run = IntervalsRun("local", "", plan, 0, 0)
        run.advance(56_000, RunReading())
        val content = runningOverlayContent(run.progress(), plan.workoutGraphBlocks().single())
        assertEquals("종료", content.action)
        assertEquals("00:04", content.timeText)
        assertTrue(content.lastBlock)
        assertTrue(content.urgent)
        assertTrue(content.details.contains("쿨다운"))
    }

    private fun plans(json: String) = JSONArray("[$json]").calendarEntries(planned = true)
}
