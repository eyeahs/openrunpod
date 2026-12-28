package com.openrunpod.pipeline

import com.openrunpod.ml.MotionLabel
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.ml.StrideMotion
import com.openrunpod.ml.TreadmillIncline

internal data class ImuTrainingState(
    val completed: Set<RawSpeedCase> = emptySet(),
    val activeCase: RawSpeedCase? = null,
    val learningRest: Boolean = false,
    val restLearned: Boolean = false,
    val preparing: Boolean = false,
    val seconds: Int = 0,
    val message: String = "",
    val treadmillNeuralReady: Boolean = false,
    val treadmillIncline: TreadmillIncline? = null,
    val treadmillMotion: StrideMotion? = null,
    val motionCounts: Map<MotionLabel, Int> = emptyMap(),
    val motionDetectorReady: Boolean = false,
    val detectedMotion: MotionLabel? = null,
) {
    val busy get() = activeCase != null || learningRest
}
