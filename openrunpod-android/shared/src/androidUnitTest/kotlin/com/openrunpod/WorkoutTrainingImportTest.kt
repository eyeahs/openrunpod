package com.openrunpod

import com.openrunpod.data.isStairActivity
import com.openrunpod.data.SessionReplay
import com.openrunpod.data.SessionStore
import com.openrunpod.data.WorkoutTrainingSelection
import com.openrunpod.pipeline.ImuTrainingRecording
import com.openrunpod.pipeline.WorkoutTargetTraining
import com.openrunpod.pipeline.WORKOUT_TARGETS
import com.openrunpod.pipeline.WorkoutBlockExclusions
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkoutTrainingImportTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun stairMarkersOverrideRenamedTrainingAndIntervalRecords() {
        val dir = folder.newFolder("20261224_181057_ml_0_10")
        val meta = File(dir, "meta.txt")
        meta.writeText("source=imu_speed_training\nlocal_interval=true\nactivity_type=StairStepper\n")
        assertTrue(dir.isStairActivity())
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { ImuTrainingRecording(dir) }
        meta.writeText("source=imu_speed_training\n")
        File(dir, "stair_labels.csv").writeText("start_idx,end_idx\n")
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { ImuTrainingRecording(dir) }
    }

    @Test
    fun extractsOnlyStableRunsAndDoesNotDuplicateArchiveAfterReselection() = runBlocking {
        val store = SessionStore(folder.newFolder()) {
            WorkoutTrainingSelection(includePreviouslyApproved = false)
        }
        val dir = store.newSessionDir("workout_test")
        File(dir, "meta.txt").writeText(
            "source=outdoor_training\nworkout_id=test\nrecording_duration_ms=144000\ninitial_incline_degrees=0.18\n",
        )
        File(dir, WORKOUT_TARGETS).writeText("0,3.9722222222222223\n66000,1.7\n76000,3.9722222222222223\n144000,\n")
        File(dir, "raw.csv").bufferedWriter().use { raw ->
            raw.appendLine("idx,gx,gy,gz,ax,ay,az")
            repeat(115200) { index ->
                val gyro = if (index % 400 < 200) 1400 else -1400
                raw.appendLine("$index,$gyro,0,0,0,0,2048")
            }
        }
        File(dir, "packet_timing.csv").bufferedWriter().use { timing ->
            timing.appendLine("first_idx,count,last_elapsed_ms,dt_ms,discontinuity")
            repeat(1440) { packet -> timing.appendLine("${packet * 80},80,${(packet + 1) * 100},1.25,false") }
        }
        val training = WorkoutTargetTraining(store)
        assertEquals(1, training.useWorkoutTargets(dir.name, grade = 1.0, angle = null))
        val extracted = store.list().single { it.isMlTraining }
        val archive = File(store.root, extracted.id)
        assertEquals(dir.name, SessionReplay.meta(archive, "source_workout_id"))
        val recording = ImuTrainingRecording(archive)
        assertEquals(28, recording.windowCount)
        assertEquals(1.0, requireNotNull(recording.treadmillIncline).settingPct, 1e-6)
        assertEquals(14.3, requireNotNull(recording.labels.events.first().labelKmh), 1e-6)
        val indices = mutableListOf<Long>()
        recording.forEachSample { index, _, _, _ -> indices += index }
        assertTrue(indices.none { it < 16000 || it in 51200..80000 || it >= 113600 })
        assertTrue(indices.any { it < 51200 } && indices.any { it > 80000 })
        assertEquals(1, training.useWorkoutTargets(dir.name, grade = 1.0, angle = null))
        assertEquals(extracted.id, store.list().single { it.isMlTraining }.id)
        assertTrue(training.loadWorkoutTargets().size in 20..28)
        WorkoutBlockExclusions.set(dir, 0L, true)
        val remaining = mutableListOf<Long>()
        ImuTrainingRecording(archive, respectTrainingExclusions = true).forEachSample { index, _, _, _ ->
            remaining += index
        }
        assertTrue(remaining.isNotEmpty())
        assertTrue(remaining.all { it >= 80_000 })
        val filteredCount = training.loadWorkoutTargets().size
        assertTrue(filteredCount in 1..27)
        WorkoutBlockExclusions.set(dir, 76_000L, true)
        assertTrue(training.loadWorkoutTargets().isEmpty())
        WorkoutBlockExclusions.set(dir, 0L, false)
        assertTrue(training.loadWorkoutTargets().isNotEmpty())

    }
}
