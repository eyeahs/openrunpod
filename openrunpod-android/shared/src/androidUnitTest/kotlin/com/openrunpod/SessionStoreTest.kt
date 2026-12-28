package com.openrunpod

import com.openrunpod.data.SessionStore
import com.openrunpod.data.StrideCsv
import com.openrunpod.data.WorkoutTrainingSelection
import com.openrunpod.pipeline.REFERENCE_FIT
import com.openrunpod.pipeline.WORKOUT_TRAINING_APPROVAL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SessionStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun existingRecordsWithoutNamesRemainVisible() {
        val store = store()
        createRecord(store, "20261120_130000")

        val record = store.list().single()
        assertEquals("20261120_130000", record.name)
        assertEquals("20261120_130000", record.id)
        assertTrue(record.hasRaw)
        assertFalse(record.isMlTraining)
        assertEquals(1, record.strides)
    }

    @Test
    fun renamedRecordKeepsItsIdRawDataAndTrainingLabelsAfterReload() {
        val store = store()
        val dir = createRecord(store, "20261120_130000")
        val rawBefore = File(dir, "raw.csv").readText()
        val stridesBefore = File(dir, "strides.csv").readText()
        val labelBefore = store.loadLabeled().single()

        store.rename(dir.name, "  저녁 러닝 / 경사 4%  ")

        val reloaded = SessionStore(store.root)
        val record = reloaded.list().single()
        assertEquals("저녁 러닝 / 경사 4%", record.name)
        assertEquals(dir.name, record.id)
        assertEquals(rawBefore, File(dir, "raw.csv").readText())
        assertEquals(stridesBefore, File(dir, "strides.csv").readText())
        val labelAfter = reloaded.loadLabeled().single()
        assertEquals(labelBefore.session, labelAfter.session)
        assertEquals(labelBefore.labelMps, labelAfter.labelMps, 0.0)
    }

    @Test
    fun renamingOneRecordLeavesOtherRecordsUntouched() {
        val store = store()
        createRecord(store, "morning")
        createRecord(store, "evening")

        store.rename("morning", "아침 달리기")

        assertEquals(mapOf("morning" to "아침 달리기", "evening" to "evening"), store.list().associate { it.id to it.name })
    }

    @Test
    fun invalidNamesDoNotReplaceExistingName() {
        val store = store()
        createRecord(store, "record")
        store.rename("record", "기존 이름")

        listOf("", "   ", "x".repeat(SessionStore.MAX_NAME_LENGTH + 1), "줄\n바꿈").forEach { name ->
            assertThrows(IllegalArgumentException::class.java) { store.rename("record", name) }
            assertEquals("기존 이름", store.list().single().name)
        }
    }

    @Test
    fun missingAndOutsideRecordsCannotBeRenamed() {
        val store = store()
        val outside = temporaryFolder.newFolder("outside")
        File(outside, "strides.csv").writeText(StrideCsv.HEADER)

        assertThrows(IllegalArgumentException::class.java) { store.rename("missing", "이름") }
        assertThrows(IllegalArgumentException::class.java) { store.rename("../outside", "이름") }
        assertFalse(File(outside, "name.txt").exists())
        assertFalse(File(store.root, "missing").exists())
    }

    @Test
    fun workoutTrainingLockResetsWithoutRemovingPriorApproval() {
        var selection = WorkoutTrainingSelection()
        val store = SessionStore(temporaryFolder.newFolder("workouts")) { selection }
        val dir = createRecord(store, "workout")
        File(dir, "meta.txt").writeText("workout_id=interval\n")
        File(dir, REFERENCE_FIT).createNewFile()
        assertFalse(store.list().single().workoutTrainingLocked)
        File(dir, WORKOUT_TRAINING_APPROVAL).createNewFile()

        assertTrue(store.list().single().workoutTrainingLocked)
        assertThrows(IllegalStateException::class.java) { store.checkWorkoutTrainingAvailable(dir) }

        selection = WorkoutTrainingSelection(includePreviouslyApproved = false)
        val unlocked = store.list().single()
        assertFalse(unlocked.workoutTrainingLocked)
        assertTrue(unlocked.hasReferenceFit)
        store.checkWorkoutTrainingAvailable(dir)

        selection = selection.copy(ids = setOf(dir.name))
        assertTrue(store.list().single().workoutTrainingLocked)
        assertThrows(IllegalStateException::class.java) { store.checkWorkoutTrainingAvailable(dir) }
    }

    private fun store() = SessionStore(temporaryFolder.newFolder("sessions"))

    private fun createRecord(
        store: SessionStore,
        id: String,
    ): File {
        val dir = store.newSessionDir(id)
        File(dir, "raw.csv").writeText("original raw data\n")
        File(dir, "strides.csv").writeText(
            StrideCsv.HEADER + "\n" + "0,300,2.5,0.75,1.8,1.8,0.0,5.0,1.0,0.0,0.0,0.2,2.4,4.0\n",
        )
        return dir
    }
}
