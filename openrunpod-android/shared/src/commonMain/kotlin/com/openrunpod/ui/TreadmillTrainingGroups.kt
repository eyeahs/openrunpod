package com.openrunpod.ui

import com.openrunpod.data.SessionSummary

internal class TreadmillTrainingGroup(
    val key: String,
    val title: String,
    val startedAtMs: Long?,
    val sessions: List<SessionSummary>,
    val activity: SessionSummary?,
)

internal fun treadmillTrainingGroups(records: List<SessionSummary>): List<TreadmillTrainingGroup> {
    val programs = records.filter { it.isTreadmillProgramActivity }.sortedByDescending { it.startedAtMs }
    val programsByKey = programs.associateBy { "program:${it.id}" }
    val stagesByKey = records.filter { it.isMlTraining }
        .groupBy { session ->
            val start = session.startedAtMs
            // Older stage recordings can be matched to their saved program activity by start time.
            val programId = session.treadmillProgramId ?: start?.takeUnless { session.isWorkoutTrainingImport }?.let { at ->
                programs.firstOrNull { program ->
                    val programStart = program.startedAtMs
                    val duration = program.durationMs
                    programStart != null && duration != null && at >= programStart && at - programStart < duration
                }?.id
            }
            when {
                programId != null -> "program:$programId"
                session.gradeCaptureId != null -> "grade:${session.gradeCaptureId}"
                else -> "session:${session.id}"
            }
        }
    return (stagesByKey.keys + programsByKey.keys).map { key ->
        val members = stagesByKey[key].orEmpty()
        val program = programsByKey[key]
        val ordered = members.sortedWith(compareBy({ it.startedAtMs ?: Long.MAX_VALUE }, { it.id }))
        val first = ordered.firstOrNull() ?: requireNotNull(program)
        TreadmillTrainingGroup(
            key,
            if (key.startsWith("session:")) trainingListTitle(first) ?: first.displayName() else localized("트레드밀 학습", "Treadmill training"),
            program?.startedAtMs ?: first.startedAtMs,
            ordered,
            program,
        )
    }.sortedWith(compareByDescending<TreadmillTrainingGroup> { it.startedAtMs }.thenByDescending { it.key })
}
