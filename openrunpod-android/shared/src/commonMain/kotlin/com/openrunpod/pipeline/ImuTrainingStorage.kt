package com.openrunpod.pipeline

import com.openrunpod.data.TrainingFoot
import com.openrunpod.ml.MotionLabel
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.ml.RawSpeedExample
import com.openrunpod.ml.SpeedInput
import com.openrunpod.ml.TreadmillIncline

internal interface ImuTrainingStorage {
    val deckOffsetPct: Double

    fun loadRawSpeedCases(input: SpeedInput): Map<RawSpeedCase, List<RawSpeedExample>>
    fun saveRawSpeedCase(case: RawSpeedCase, data: Map<SpeedInput, List<RawSpeedExample>>)
    fun loadMotionWindows(): Map<MotionLabel, List<DoubleArray>>
    fun openArchive(
        case: RawSpeedCase,
        incline: TreadmillIncline,
        speedMps: Double,
        corrections: SpeedCorrections,
        foot: TrainingFoot,
        purpose: TreadmillCapture,
        gait: TreadmillGait?,
        gradeCaptureStep: GradeCaptureStep?,
        treadmillProgramId: String?,
    ): ImuTrainingArchiveSink?
}

internal interface ImuTrainingArchiveSink {
    fun recordPacket(firstIndex: Long, bytes: ByteArray) {}
    fun push(index: Long, raw: ShortArray, offset: Int, dt: Double)
    fun acceptWindow()
    fun resetWindow()
    fun close(publish: Boolean): String?
}

internal expect class ImuTrainingStorageException : Exception
