package com.openrunpod

import com.openrunpod.data.RunningSample
import com.openrunpod.intervals.workoutTargetSpeedMps
import com.openrunpod.pipeline.stableIntervalPrediction
import com.openrunpod.pipeline.WORKOUT_TARGETS
import com.openrunpod.pipeline.WorkoutSpeedReference
import com.openrunpod.pipeline.WorkoutBlockExclusions
import com.openrunpod.pipeline.ActivityRecordReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkoutSpeedReferenceTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun waitsLongerForLargerBeltSpeedChangesAndTrimsEdges() {
        File(directory.root, WORKOUT_TARGETS).writeText("1000,3.0\n30000,4.0\n60000,7.0\n100000,\n")
        val reference = WorkoutSpeedReference(directory.root)
        assertNull(reference.speed(12_000.0, 14_000.0))
        assertEquals(3.0, reference.speed(13_000.0, 15_000.0)!!, 0.001)
        assertNull(reference.speed(27_000.0, 29_000.0))
        assertNull(reference.speed(43_000.0, 45_000.0))
        assertEquals(4.0, reference.speed(46_000.0, 48_000.0)!!, 0.001)
        assertNull(reference.speed(85_000.0, 87_000.0))
        assertEquals(7.0, reference.speed(90_000.0, 92_000.0)!!, 0.001)
        assertNull(reference.speed(100_000.0, 102_000.0))
    }

    @Test
    fun excludesWalkingTargetsAndUsesThemForTheNextRamp() {
        val walking = 6.5 / 3.6
        File(directory.root, WORKOUT_TARGETS).writeText("0,$walking\n30000,3.0\n60000,\n")
        val reference = WorkoutSpeedReference(directory.root)
        assertNull(reference.speed(20_000.0, 22_000.0))
        assertNull(reference.speed(45_000.0, 47_000.0))
        assertEquals(3.0, reference.speed(47_000.0, 49_000.0)!!, 0.001)
    }

    @Test
    fun intervalTrimsAndStabilityUseTimeAndPredictionVariation() {
        File(directory.root, WORKOUT_TARGETS).writeText("0,3.8\n180000,\n")
        val reference = WorkoutSpeedReference(directory.root)
        assertNull(reference.stableTarget(19_999.0, 28_000.0, 20_000.0, 5_000.0))
        assertEquals(3.8, reference.stableTarget(167_000.0, 175_000.0, 20_000.0, 5_000.0)!!.second, 0.001)
        assertNull(reference.stableTarget(168_000.0, 176_000.0, 20_000.0, 5_000.0))
        val stable = (0..8).map { second ->
            RunningSample(second * 1000L, 1.0, 3.0, 180.0, 3.0, gradePct = 2.0)
        }
        assertTrue(stableIntervalPrediction(stable, 0.0, 8000.0))
        assertFalse(stableIntervalPrediction(stable.mapIndexed { index, row ->
            if (index == 4) row.copy(speedMps = 4.0) else row
        }, 0.0, 8000.0))
        assertFalse(stableIntervalPrediction(stable.filterIndexed { index, _ -> index !in 2..5 }, 0.0, 8000.0))
    }

    @Test
    fun persistsExclusionByBlockStartAndReadsRecordedMeasurementsWithoutRawReplay() {
        val dir = directory.root
        File(dir, "meta.txt").writeText("recording_duration_ms=180000\n")
        File(dir, WORKOUT_TARGETS).writeText("0,3.0\n60000,3.0\n120000,3.0\n180000,\n")
        File(dir, RunningSample.FILE).writeText(RunningSample.HEADER + "\n" +
            "30000,1,3,180,3,,,,2\n90000,1,3,180,3.1,,,,2\n")
        val initial = ActivityRecordReader.read(dir)
        assertEquals(3, initial.blocks.size)
        assertEquals(2, initial.measurements.size)
        assertEquals(10.8, initial.measurements.first().speedKmh!!, .001)
        WorkoutBlockExclusions.set(dir, 60_000, true)
        assertEquals(setOf(60_000L), WorkoutBlockExclusions.read(dir))
        val reference = WorkoutSpeedReference(dir)
        assertNull(reference.stableTarget(80_000.0, 88_000.0, 20_000.0, 5_000.0))
        assertEquals(3.0, reference.stableTarget(20_000.0, 28_000.0, 20_000.0, 5_000.0)!!.second, .001)
        assertEquals(3.0, reference.stableTarget(140_000.0, 148_000.0, 20_000.0, 5_000.0)!!.second, .001)
        assertEquals(listOf(false, true, false), ActivityRecordReader.read(dir).blocks.map { it.excluded })
        assertEquals(2, ActivityRecordReader.read(dir).measurements.size)
        WorkoutBlockExclusions.set(dir, 60_000, false)
        assertTrue(WorkoutBlockExclusions.read(dir).isEmpty())
        assertEquals(3.0, WorkoutSpeedReference(dir).stableTarget(80_000.0, 88_000.0, 20_000.0, 5_000.0)!!.second, .001)
    }

    @Test
    fun acceptsOnlySingleAbsolutePacesAndSpeeds() {
        assertEquals(3.0, workoutTargetSpeedMps("10.8km/h · 1%")!!, 0.001)
        assertEquals(4.0, workoutTargetSpeedMps("4:10/km")!!, 0.001)
        assertNull(workoutTargetSpeedMps("4:10–4:30/km"))
        assertNull(workoutTargetSpeedMps("10–12km/h"))
        assertNull(workoutTargetSpeedMps("90% threshold"))
    }
}
