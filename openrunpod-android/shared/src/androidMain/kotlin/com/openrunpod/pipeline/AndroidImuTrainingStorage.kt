package com.openrunpod.pipeline

import com.openrunpod.data.Prefs
import com.openrunpod.data.SessionStore
import com.openrunpod.data.TrainingFoot
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.ml.RawSpeedExample
import com.openrunpod.ml.SpeedInput
import com.openrunpod.ml.TreadmillIncline
import java.io.IOException

internal actual typealias ImuTrainingStorageException = IOException

internal fun createImuTraining(
    prefs: Prefs,
    store: SessionStore? = null,
    onValidationSaved: (String) -> Unit = {},
    onExerciseSaved: (String) -> Unit = {},
): ImuTraining = ImuTraining(AndroidImuTrainingStorage(prefs, store), onExerciseSaved, onValidationSaved)

private class AndroidImuTrainingStorage(
    private val prefs: Prefs,
    private val store: SessionStore?,
) : ImuTrainingStorage {
    override val deckOffsetPct get() = prefs.deckOffsetPct
    override fun loadRawSpeedCases(input: SpeedInput) = prefs.loadRawSpeedCases(input)

    override fun saveRawSpeedCase(case: RawSpeedCase, data: Map<SpeedInput, List<RawSpeedExample>>) =
        prefs.saveRawSpeedCase(case, data)

    override fun loadMotionWindows() = prefs.loadMotionWindows()

    override fun openArchive(
        case: RawSpeedCase,
        incline: TreadmillIncline,
        speedMps: Double,
        corrections: SpeedCorrections,
        foot: TrainingFoot,
        purpose: TreadmillCapture,
        gait: TreadmillGait?,
        gradeCaptureStep: GradeCaptureStep?,
        treadmillProgramId: String?,
    ): ImuTrainingArchiveSink? =
        store?.let {
            ImuTrainingArchive(
                it, case, incline, speedMps, corrections, foot, purpose, gait,
                gradeCaptureStep = gradeCaptureStep,
                treadmillProgramId = treadmillProgramId,
            )
        }
}
