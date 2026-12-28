package com.openrunpod

import com.garmin.fit.Decode
import com.garmin.fit.LapMesgListener
import com.garmin.fit.MesgBroadcaster
import com.garmin.fit.RecordMesgListener
import com.garmin.fit.SessionMesgListener
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import com.garmin.fit.WorkoutStepMesgListener
import com.openrunpod.algo.StairElevation
import com.openrunpod.algo.Stride
import com.openrunpod.data.IntervalsCalendarEntry
import com.openrunpod.data.IntervalsWorkoutStep
import com.openrunpod.data.SessionRecorder
import com.openrunpod.data.STAIR_ACTIVITY_SOURCE
import com.openrunpod.data.STAIR_STEPPER
import com.openrunpod.data.calendarEntries
import com.openrunpod.intervals.IntervalsRun
import com.openrunpod.intervals.IntervalsRunStore
import com.openrunpod.intervals.RunReading
import com.openrunpod.intervals.readWorkoutBlockLaps
import com.openrunpod.ml.MotionLabel
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

class IntervalsTrainingTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun stairElevationSumsMeasuredStrideHeightOnceAndRejectsAmbiguousChanges() {
        val step = Stride(0, 400, 1.0, 0.5, 0.3, 0.32, 4.0, 1.5, 0.0, 0.2, 0.6)
        val elevation = StairElevation()
            .add(step, MotionLabel.StairsUp)
            .add(step.copy(vertM = 0.36), MotionLabel.StairsUp)
            .add(step.copy(vertM = -0.31), MotionLabel.StairsDown)
            .add(step, MotionLabel.Walking)
            .add(step.copy(vertM = 0.02), MotionLabel.StairsUp)
            .add(step.copy(residualV = 3.0), MotionLabel.StairsUp)
            .add(step.copy(vertM = -0.1), MotionLabel.StairsUp)
        assertEquals(0.68, elevation.ascentM!!, 1e-9)
        assertEquals(0.31, elevation.descentM!!, 1e-9)
        assertEquals(0.155, elevation.latestStepHeightM!!, 1e-9)
        assertEquals(4, elevation.climbedSteps)
        assertEquals(2, elevation.descendedSteps)
        assertEquals(2, StairElevation().add(step, null).climbedSteps)
    }

    @Test
    fun stepmillUsesConfiguredHeightAndWritesSampleAlignedLabels() {
        val stride = Stride(10, 410, 1.0, 0.4, 0.4, 0.0, 4.0, 1.5, 0.0, 0.2, 0.6)
        val elevation = StairElevation(stepmillHeightM = 0.18).add(stride, null)
        assertEquals(2, elevation.climbedSteps)
        assertEquals(0.36, elevation.ascentM!!, 1e-9)
        assertEquals(elevation, elevation.add(stride.copy(satFrac = 0.02), null))

        val dir = folder.newFolder()
        SessionRecorder(dir, mapOf("source" to STAIR_ACTIVITY_SOURCE)).use { recorder ->
            recorder.writeRaw(10, shortArrayOf(1, 2, 3, 4, 5, 6), 0)
            recorder.writePacketTiming(10, 1, 10, 1.2, false)
            recorder.writeStairLabel(stride, 1000, null, elevation.climbedSteps, elevation.descendedSteps)
        }
        assertEquals("10,1,2,3,4,5,6", File(dir, "raw.csv").readLines().last())
        assertEquals("10,1,10,1.2,false", File(dir, "packet_timing.csv").readLines().last())
        assertEquals("10,410,1000,,2,0", File(dir, "stair_labels.csv").readLines().last())
    }

    @Test
    fun offlineStairActivitySavesFitAndCanBeUploadedAfterConnecting() {
        val workout = IntervalsCalendarEntry(
            "", "2026-11-24", "", "계단 활동", STAIR_STEPPER, false, false, null, null,
            listOf(IntervalsWorkoutStep("계단 활동")),
        )
        val run = IntervalsRun("123-abcd", "", workout, 1_800_000_000_000, 0)
        (0L..3_000L step 200).forEach { time ->
            run.advance(time, RunReading(heartRate = 125, stairDirection = if (time < 1_500) 1 else 2))
        }
        val root = folder.newFolder()
        val store = IntervalsRunStore(root)
        store.save(run.finish().copy(elevation = StairElevation(ascentM = 12.4, descentM = 6.6, climbedSteps = 68, descendedSteps = 36)))
        assertFalse(store.list(null).single().canUpload)
        assertEquals(STAIR_STEPPER, store.list("athlete").single().sport)
        assertTrue(store.list("athlete").single().canUpload)
        assertEquals(12.4, store.list("athlete").single().ascentM!!, 1e-9)
        assertEquals(6.6, store.list("athlete").single().descentM!!, 1e-9)
        assertEquals(68, store.list("athlete").single().climbedSteps)
        assertEquals(36, store.list("athlete").single().descendedSteps)
        val directions = mutableListOf<Int>()
        val broadcaster = MesgBroadcaster(Decode())
        broadcaster.addListener(SessionMesgListener { session ->
            assertEquals(Sport.FITNESS_EQUIPMENT, session.sport)
            assertEquals(SubSport.STAIR_CLIMBING, session.subSport)
            assertNull(session.totalDistance)
            assertEquals(12, session.totalAscent.toInt())
            assertEquals(7, session.totalDescent.toInt())
        })
        broadcaster.addListener(RecordMesgListener { record ->
            assertNull(record.distance)
            record.developerFields.firstOrNull { it.name == "footpod_stair_direction" }
                ?.value?.let { directions.add((it as Number).toInt()) }
        })
        File(root, "123-abcd/activity.fit").inputStream().use(broadcaster::run)
        assertEquals(setOf(1, 2), directions.toSet())
    }

    @Test
    fun scheduledRunExpandsRepeatsAndPreservesDistanceAndPaceTargets() {
        val entries = JSONArray(
            """
            [
              {"id":7,"type":"Run","name":"Speed repeats","start_date_local":"2026-11-24T07:30:00",
                "workout_doc":{"steps":[{"duration":600,"warmup":true},
                  {"reps":2,"steps":[{"distance":1000,"duration":240,"pace":{"start":220,"end":260,"units":"secs/km"}},
                    {"duration":120,"intensity":"recovery"}]}]}},
              {"id":8,"type":"WeightTraining","start_date_local":"2026-11-24T14:00:00"}
            ]
            """.trimIndent(),
        ).calendarEntries(planned = true)
        val run = entries.first()
        assertEquals("07:30", run.time)
        assertEquals(5, run.steps.size)
        assertEquals(1000.0, run.steps[1].distanceM!!, 0.0)
        assertEquals("3:40–4:20/km", run.steps[1].target)
        assertEquals("2/2 반복", run.steps[3].cue)
        assertTrue(run.steps[2].recovery)
        assertFalse(entries.last().isRun)
        assertTrue(entries.last().steps.isEmpty())
    }

    @Test
    fun autoAdvancesByMeasuredDistanceAndExcludesPauseAndUnmeasuredDistance() {
        val run = run(IntervalsWorkoutStep("run", durationMs = 20_000, distanceM = 4.0), IntervalsWorkoutStep("recovery", 1_000))
        val reading = RunReading(4.0, -1.2, 87.5, 152)
        run.advance(400, RunReading())
        assertEquals(0.0, run.progress().distanceM, 0.0)
        assertEquals(0, run.progress().stepIndex)
        run.advance(500, reading)
        run.advance(1000, reading)
        run.togglePause()
        run.advance(30_000, reading)
        assertEquals(1_000L, run.progress().elapsedMs)
        assertEquals(2.0, run.progress().distanceM, 0.0)
        run.togglePause()
        run.advance(30_100, reading)
        run.advance(30_600, reading)
        assertEquals(1, run.progress().stepIndex)
        run.advance(31_100, RunReading())
        run.advance(31_600, RunReading())
        assertTrue(run.finished)
        val result = run.finish()
        assertEquals(2600L, result.elapsedMs)
        assertEquals(4.0, result.laps[0].distanceM, 0.0)
        assertEquals(6.0, result.distanceM, 0.0)
        assertNull(result.points.last().reading.gradePct)
    }

    @Test
    fun fitRoundTripContainsMeasuredSpeedSignedGradeCadenceAndActualLaps() {
        val run = run(
            IntervalsWorkoutStep("fast", 2_000, target = "15 km/h · 10%"),
            IntervalsWorkoutStep("recovery", 2_000, recovery = true),
        )
        val measured = RunReading(2.5, -1.25, 87.5, 144)
        run.advance(0, measured)
        (200L..2_000L step 200).forEach { run.advance(it, measured) }
        run.advance(2_200, RunReading())
        (2_400L..4_000L step 200).forEach { run.advance(it, RunReading()) }

        val root = folder.newFolder()
        val store = IntervalsRunStore(root)
        store.save(run.finish())
        assertFalse(store.list("another-athlete").single().canUpload)
        val saved = store.list("athlete").single()
        assertTrue(saved.canUpload)
        assertEquals(-1.25, saved.averageGradePct!!, 0.001)
        assertEquals(listOf("fast", "recovery"), saved.laps.map { it.title })
        assertEquals(2.5, saved.laps.first().averageSpeedMps!!, 0.001)
        val dir = File(root, saved.id)
        val signedGrades = mutableListOf<Float?>()
        val recordedFootpodGrades = mutableListOf<Float>()
        val speeds = mutableListOf<Float?>()
        val cadences = mutableListOf<Double?>()
        val laps = mutableListOf<Float>()
        val stepIndices = mutableListOf<Int>()
        val stepNames = mutableListOf<String>()
        val decode = Decode()
        val broadcaster = MesgBroadcaster(decode)
        broadcaster.addListener(RecordMesgListener { record ->
            signedGrades += record.grade
            record.developerFields.firstOrNull { it.name == "footpod_grade_pct" }?.floatValue?.let(recordedFootpodGrades::add)
            speeds += record.enhancedSpeed
            cadences += record.cadence?.let { it + (record.fractionalCadence?.toDouble() ?: 0.0) }
            assertNull(record.positionLat)
        })
        broadcaster.addListener(WorkoutStepMesgListener { stepNames += it.wktStepName })
        broadcaster.addListener(LapMesgListener {
            laps += it.totalTimerTime
            stepIndices += it.wktStepIndex
        })
        File(dir, "activity.fit").inputStream().use(broadcaster::run)
        assertNotNull(speeds.first())
        assertTrue(speeds.filterNotNull().all { it == 2.5f })
        assertTrue(signedGrades.filterNotNull().all { it == -1.25f })
        assertTrue(cadences.filterNotNull().all { it == 87.5 })
        assertTrue(signedGrades.any { it == null })
        assertEquals(signedGrades.filterNotNull(), recordedFootpodGrades)
        assertEquals(listOf(2.0f, 2.0f), laps)
        assertEquals(listOf(0, 1), stepIndices)
        assertEquals(listOf("fast", "recovery"), stepNames)
        val blocks = readWorkoutBlockLaps(dir)
        assertEquals(listOf(0 to 2, 2 to 4), blocks.map { it.startSecond to it.endSecond })
        assertEquals(listOf(false, true), blocks.map { it.recovery })
    }

    @Test
    fun warmupIsExcludedAndPreviousCreatesAnotherMeasuredLap() {
        val workout = IntervalsCalendarEntry(
            "7", "2026-11-24", "", "Intervals", "Run", true, true, null, null,
            listOf(IntervalsWorkoutStep("Fast", 6_000), IntervalsWorkoutStep("Easy", 6_000)),
        )
        val warmupTime = Instant.parse("2026-11-24T00:00:00Z").toEpochMilli()
        val run = IntervalsRun("run", "athlete", workout, warmupTime, 0, warmingUp = true)
        val reading = RunReading(4.0, 2.0, 87.0)
        run.advance(1_000, reading)
        run.advance(2_000, reading)
        assertEquals(2_000L, run.progress().warmupElapsedMs)
        assertEquals(0.0, run.progress().distanceM, 0.0)
        run.beginBlocks(2_000, warmupTime + 2_000, reading)
        assertNull(run.progress().warmupElapsedMs)
        run.advance(2_500, reading)
        run.next()
        run.advance(3_000, reading)
        run.previous()
        run.advance(3_500, reading)
        val recorded = run.finish()
        assertEquals(warmupTime + 2_000, recorded.startedAtMs)
        assertEquals(listOf("Fast", "Easy", "Fast"), recorded.laps.map { it.title })
        assertEquals(1_500L, recorded.elapsedMs)
        assertEquals(6.0, recorded.distanceM, 0.001)
    }

    private fun run(vararg steps: IntervalsWorkoutStep) = IntervalsRun(
        "1795500000000-abcdef", "athlete",
        IntervalsCalendarEntry("7", "2026-11-24", "", "Intervals", "Run", true, true, null, null, steps.toList()),
        Instant.parse("2026-11-24T00:00:00Z").toEpochMilli(), 0,
    )
}
