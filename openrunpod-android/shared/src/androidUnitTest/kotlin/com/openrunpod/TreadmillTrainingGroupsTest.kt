package com.openrunpod

import com.openrunpod.data.SessionSummary
import com.openrunpod.ui.treadmillTrainingGroups
import org.junit.Assert.assertEquals
import org.junit.Test

class TreadmillTrainingGroupsTest {
    @Test
    fun savedProgramIdKeepsStagesTogetherAndSeparatesResumedRuns() {
        val records = listOf(
            record("stage-2", 200, program = "first", grade = "plan"),
            record("stage-1", 100, program = "first", grade = "plan"),
            record("stage-3", 300, program = "resumed", grade = "plan"),
        )

        val groups = treadmillTrainingGroups(records)

        assertEquals(listOf(listOf("stage-3"), listOf("stage-1", "stage-2")),
            groups.map { group -> group.sessions.map { it.id } })
    }

    @Test
    fun oldStagesUseProgramStartAndDurationWithoutAbsorbingImportsOrStandaloneRecords() {
        val records = listOf(
            record("program", 100, programDuration = 200),
            record("legacy-2", 250),
            record("legacy-1", 150),
            record("legacy-grade-1", 350, grade = "old-plan"),
            record("legacy-grade-2", 400, grade = "old-plan"),
            record("outside", 300),
            record("import", 160, imported = true),
        )

        val groups = treadmillTrainingGroups(records)

        assertEquals(listOf(
            listOf("legacy-grade-1", "legacy-grade-2"),
            listOf("outside"),
            listOf("import"),
            listOf("legacy-1", "legacy-2"),
        ), groups.map { group -> group.sessions.map { it.id } })
        assertEquals(100L, groups.last().startedAtMs)
        assertEquals("program", groups.last().activity?.id)
        assertEquals(null, groups.first().activity)
    }

    @Test
    fun programWithoutRemainingStagesStaysVisible() {
        val groups = treadmillTrainingGroups(listOf(record("program", 100, programDuration = 200)))
        assertEquals("program", groups.single().activity?.id)
        assertEquals(emptyList<SessionSummary>(), groups.single().sessions)
    }

    private fun record(
        id: String,
        start: Long,
        program: String? = null,
        grade: String? = null,
        imported: Boolean = false,
        programDuration: Long? = null,
    ) = SessionSummary(
        id = id,
        strides = 0,
        labeled = 0,
        labelsKmh = emptyList(),
        gradesPct = emptyList(),
        hasRaw = true,
        replayed = false,
        isMlTraining = programDuration == null,
        startedAtMs = start,
        durationMs = programDuration,
        gradeCaptureId = grade,
        treadmillProgramId = program,
        isTreadmillProgramActivity = programDuration != null,
        isWorkoutTrainingImport = imported,
    )
}
