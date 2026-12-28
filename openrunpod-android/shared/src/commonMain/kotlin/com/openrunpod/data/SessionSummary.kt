package com.openrunpod.data

import com.openrunpod.ui.localized

internal const val MAX_SESSION_NAME_LENGTH = 80

enum class TrainingFoot(val value: String, private val ko: String, private val en: String) {
    Left("left", "왼발", "Left"),
    Right("right", "오른발", "Right");

    val label get() = localized(ko, en)
}

class SessionSummary(
    val id: String,
    val strides: Int,
    val labeled: Int,
    val labelsKmh: List<Double>,
    val gradesPct: List<Double>,
    val hasRaw: Boolean,
    val replayed: Boolean,
    val name: String = id,
    val intervalsUpload: IntervalsUploadReceipt? = null,
    val isMlTraining: Boolean = false,
    val trainingFoot: TrainingFoot? = null,
    val trainingReferenceGradePct: Double? = null,
    val validationOnly: Boolean = false,
    val trainingSettingGradePct: Double? = null,
    val trainingWindows: Int = 0,
    val trainingGait: String? = null,
    val workoutRaw: Boolean = false,
    val workoutTargets: Boolean = false,
    val workoutSettingGrade: Double? = null,
    val workoutDeckAngle: Double? = null,
    val workoutTrainingLocked: Boolean = false,
    val workoutTargetsApproved: Boolean = false,
    val hasReferenceFit: Boolean = false,
    val workoutRawFinished: Boolean = false,
    val startedAtMs: Long? = null,
    val durationMs: Long? = null,
    val gradeCaptureId: String? = null,
    val gradeCaptureRole: String? = null,
    val gradeCaptureStepIndex: Int? = null,
    val gradeCapturePlanKey: String? = null,
    val treadmillProgramId: String? = null,
    val isTreadmillProgramActivity: Boolean = false,
    val isWorkoutTrainingImport: Boolean = false,
)
