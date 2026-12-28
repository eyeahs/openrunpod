package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import com.openrunpod.algo.Vec3
import com.openrunpod.ml.LiveRawSpeedWindows
import com.openrunpod.ml.MotionClassifier
import com.openrunpod.ml.MotionLabel
import com.openrunpod.ml.NeuralStrideModel
import com.openrunpod.ml.RAW_FEATURE_COUNT
import com.openrunpod.ml.RestingGyroBias
import com.openrunpod.ml.StrideMotion
import com.openrunpod.ml.TREADMILL_HIDDEN_LAYERS
import com.openrunpod.ml.TreadmillIncline
import com.openrunpod.ml.hasRunningSignal

internal val TREADMILL_STRIDE_TITLE = localized("6축 신경망 · 은닉층 ${TREADMILL_HIDDEN_LAYERS.size}개 · 트레드밀 경사 입력", "Six-axis neural network · ${TREADMILL_HIDDEN_LAYERS.size} hidden layers · treadmill grade input")

internal class ImuSpeedPredictor(private val onMotion: ((StrideMotion?) -> Unit)? = null) {
    private val windows = LiveRawSpeedWindows(includeMotionFeatures = true)
    private val stillness = RestingGyroBias(duration = 1.5)
    private var previousCandidate: MotionLabel? = null
    private val axes = DoubleArray(6)
    var model: NeuralStrideModel? = null
        set(value) {
            if (field === value) return
            field = value
            reset()
        }
    var incline: TreadmillIncline? = null
        set(value) {
            if (field == value) return
            field = value
            motion = null
        }
    var classifier: MotionClassifier? = null
        set(value) {
            field = value
            reset()
        }
    var detectedMotion: MotionLabel? = null
        private set
    var motion: StrideMotion? = null
        private set

    fun push(rawAcc: Vec3, rawGyro: Vec3, dt: Double) {
        val rests = stillness.push(rawAcc * ACC_SCALE, rawGyro * GYRO_SCALE, dt)
        if (rests != null) {
            detectedMotion = MotionLabel.Stationary
            previousCandidate = null
            motion = null
        } else if (stillness.seconds == 0.0 && detectedMotion == MotionLabel.Stationary) {
            detectedMotion = null
            previousCandidate = null
        }

        val treadmill = incline
        if (classifier == null && (model == null || treadmill == null)) return
        fillImuAxes(rawAcc, rawGyro, axes)
        val features = windows.push(axes, dt) ?: return
        val stationary = detectedMotion == MotionLabel.Stationary
        if (!stationary) {
            val candidate = classifier?.classify(features)
            detectedMotion = candidate.takeIf { it == previousCandidate }
            previousCandidate = candidate
        }
        motion = if (!stationary && treadmill != null && hasRunningSignal(features) &&
            (classifier == null || detectedMotion == MotionLabel.Running)
        ) model?.predict(features.copyOf(RAW_FEATURE_COUNT), treadmill) else null
        onMotion?.invoke(motion)
    }

    fun reset() {
        windows.reset()
        stillness.reset()
        motion = null
        detectedMotion = null
        previousCandidate = null
    }
}
