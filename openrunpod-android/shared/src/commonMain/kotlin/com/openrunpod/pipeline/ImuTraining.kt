package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import com.openrunpod.algo.AccelCalibration
import com.openrunpod.algo.AccelCalibrator
import com.openrunpod.algo.GyroCalibration
import com.openrunpod.algo.Vec3
import com.openrunpod.data.TrainingFoot
import com.openrunpod.ml.HISTORY_WINDOW_SECONDS
import com.openrunpod.ml.HistorySpeedWindows
import com.openrunpod.ml.MIN_RAW_WINDOWS_PER_CASE
import com.openrunpod.ml.ImuMetricExample
import com.openrunpod.ml.MOTION_WINDOWS_PER_LABEL
import com.openrunpod.ml.RAW_FEATURE_COUNT
import com.openrunpod.ml.MotionClassifier
import com.openrunpod.ml.MotionLabel
import com.openrunpod.ml.NeuralStrideModel
import com.openrunpod.ml.RAW_PREPARE_MS
import com.openrunpod.ml.RAW_TRAINING_SECONDS
import com.openrunpod.ml.RAW_WINDOWS_PER_CASE
import com.openrunpod.ml.REST_TRAINING_SECONDS
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.ml.RawSpeedExample
import com.openrunpod.ml.RawSpeedWindow
import com.openrunpod.ml.RestingGyroBias
import com.openrunpod.ml.RestLearningMonitor
import com.openrunpod.ml.SpeedInput
import com.openrunpod.ml.TreadmillIncline
import com.openrunpod.ml.hasRunningSignal
import com.openrunpod.platform.toRadians
import com.openrunpod.protocol.PodProtocol
import kotlin.math.ceil

internal class ImuTraining(
    private val storage: ImuTrainingStorage,
    private val onExerciseSaved: (String) -> Unit,
    private val onValidationSaved: (String) -> Unit = {},
) {
    private val completed = storage.loadRawSpeedCases(SpeedInput.RAW).keys.toMutableSet()
    private val predictions = ImuSpeedPredictor()
    private val captureWindow = RawSpeedWindow()
    private val captureAxes = DoubleArray(6)
    private val examples = mutableListOf<RawSpeedExample>()
    private var programExamples: MutableMap<RawSpeedCase, List<RawSpeedExample>>? = null
    private val learnedMotion = storage.loadMotionWindows().toMutableMap()
    private var runningWindows = emptyList<DoubleArray>()
    private data class RestSample(val acc: Vec3, val gyro: Vec3, val dt: Double)

    private val restSamples = mutableListOf<RestSample>()
    private val rest = RestLearningMonitor(REST_TRAINING_SECONDS.toDouble())
    private val biasCollector = RestingGyroBias()
    private var gyroBias: Vec3? = null
    private var captureCorrections: SpeedCorrections? = null
    private var archive: ImuTrainingArchiveSink? = null
    private var case: RawSpeedCase? = null
    private var foot = TrainingFoot.Left
    private var purpose = TreadmillCapture.Training
    private var gait: TreadmillGait? = null
    private var gradeCaptureStep: GradeCaptureStep? = null
    private var treadmillProgramId: String? = null
    private var learningRest = false
    private var captureIncline = TreadmillIncline(0.0, 0.0)
    private var speedMps = 0.0
    private var captureAt = 0L
    private var deadline = 0L
    private var timedCase = false
    private var message = ""
    val motion get() = predictions.motion
    val detectedMotion get() = predictions.detectedMotion
    val busy get() = case != null || learningRest
    var savedRestCaptures = 0
        private set
    var savedExercises = 0
        private set
    val modelReady get() = predictions.model != null

    fun setModel(model: NeuralStrideModel?) {
        predictions.model = model
    }

    fun setMotionExamples(
        records: Collection<ImuMetricExample>,
        runningArchive: List<DoubleArray>,
        otherArchives: Map<MotionLabel, List<DoubleArray>>,
    ) {
        val windows = runningArchive.ifEmpty { records.flatMap { record -> record.strideMotion.map { it.features } } }
        val count = minOf(windows.size, MOTION_WINDOWS_PER_LABEL)
        runningWindows = List(count) { windows[it * windows.size / count] }
        for ((label, rebuilt) in otherArchives) {
            val cached = learnedMotion[label].orEmpty()
            val legacyCount = (cached.size - rebuilt.size).coerceAtLeast(0)
            learnedMotion[label] = cached.take(legacyCount).filter { it.size == RAW_FEATURE_COUNT } + rebuilt
        }
        updateMotionClassifier()
    }

    private fun updateMotionClassifier() {
        predictions.classifier = MotionClassifier.fit(runningWindows, learnedMotion)
    }

    fun restoreCases(cases: Set<RawSpeedCase>) {
        completed.retainAll(setOf(RawSpeedCase.stationary))
        completed.addAll(cases)
    }

    fun beginProgram() {
        check(programExamples == null)
        programExamples = linkedMapOf()
    }

    fun finishProgram(save: Boolean) {
        val pending = programExamples ?: return
        programExamples = null
        if (save) {
            for ((selected, rows) in pending) {
                storage.saveRawSpeedCase(selected, mapOf(SpeedInput.RAW to rows))
                completed += selected
            }
        }
    }

    fun finishCurrentProgramStep() {
        case?.let { selected ->
            try {
                finishExercise(selected)
            } catch (_: ImuTrainingStorageException) {
                cancel(localized("현재 학습 구간을 저장하지 못했습니다.", "Could not save the current training segment."))
            }
        }
    }

    fun startCase(
        selected: RawSpeedCase,
        now: Long,
        foot: TrainingFoot = TrainingFoot.Left,
        purpose: TreadmillCapture = TreadmillCapture.Training,
        gait: TreadmillGait? = null,
        gradeCaptureStep: GradeCaptureStep? = null,
        durationSeconds: Int? = null,
        treadmillProgramId: String? = null,
    ) {
        if (busy) return
        case = RawSpeedCase.exercise(selected.grade, selected.speed) ?: return
        this.foot = foot
        this.purpose = purpose
        this.gait = gait
        this.gradeCaptureStep = gradeCaptureStep
        this.treadmillProgramId = treadmillProgramId
        speedMps = selected.speed / 3.6
        captureIncline = TreadmillIncline.fromDeckOffset(storage.deckOffsetPct, selected.grade)
        captureAt = now + RAW_PREPARE_MS
        timedCase = durationSeconds != null
        deadline = if (durationSeconds == null) captureAt + RAW_TRAINING_SECONDS * 1_000L
            else now + durationSeconds * 1_000L
        message = ""
    }

    fun setPreparingGait(now: Long, gait: TreadmillGait) {
        if (case != null && now < captureAt && gradeCaptureStep == null) this.gait = gait
    }

    fun startRest(now: Long) {
        if (busy) return
        learningRest = true
        captureAt = now
        deadline = now + 30_000L
        message = ""
    }

    fun cancel(reason: String) {
        if (!busy) return
        case = null
        learningRest = false
        resetRest()
        captureCorrections = null
        val closing = runCatching { archive?.close(publish = false) }
        archive = null
        captureWindow.reset()
        examples.clear()
        message = if (closing.isFailure) localized("원시 기록을 마감하지 못했습니다.", "Could not finalize the raw recording.") else reason
    }

    fun interrupt(disconnected: Boolean = false) {
        if (disconnected) gyroBias = null
        biasCollector.reset()
        resetRest()
        archive?.resetWindow()
        captureWindow.reset()
        predictions.reset()
    }

    private fun resetRest() {
        rest.reset()
        restSamples.clear()
    }

    private fun captureRest(rawAcc: Vec3, rawGyro: Vec3, dt: Double) {
        val bias = rest.push(rawAcc * ACC_SCALE, rawGyro * GYRO_SCALE, dt)
        if (bias == null && rest.seconds == 0.0) {
            restSamples.clear()
            return
        }
        restSamples += RestSample(rawAcc, rawGyro, dt)
        if (bias == null) return

        for (sample in restSamples) {
            fillImuAxes(sample.acc, sample.gyro, captureAxes)
            captureWindow.push(captureAxes, sample.dt)?.let { examples += RawSpeedExample(it, 0.0) }
        }
        gyroBias = bias
        saveExamples(RawSpeedCase.stationary)
        savedRestCaptures++
        cancel(localized("10초 정지 데이터를 저장했습니다.", "Saved 10 seconds of stationary data."))
    }

    fun push(
        raw: ShortArray,
        offset: Int,
        dt: Double,
        sampleAt: Double,
        index: Long = 0L,
        treadmillIncline: TreadmillIncline? = null,
        packetFirstIndex: Long = 0L,
        packetBytes: ByteArray? = null,
    ) {
        val rawGyro = raw.gyroLsb(offset)
        val rawAcc = raw.accelLsb(offset)
        if (gyroBias == null) gyroBias = biasCollector.push(rawAcc * ACC_SCALE, rawGyro * GYRO_SCALE, dt)
        if (learningRest && sampleAt >= captureAt && sampleAt < deadline) captureRest(rawAcc, rawGyro, dt)

        val selected = case
        if (selected != null && sampleAt >= captureAt) {
            try {
                if (sampleAt >= deadline) {
                    finishExercise(selected)
                } else {
                    if (captureCorrections == null) {
                        val corrections = SpeedCorrections(gyroBias, null, null)
                        captureCorrections = corrections
                        archive = storage.openArchive(
                            selected, captureIncline, speedMps, corrections, foot, purpose, gait, gradeCaptureStep, treadmillProgramId,
                        )
                    }
                    archive?.push(index, raw, offset, dt)
                    if (packetBytes != null) archive?.recordPacket(packetFirstIndex, packetBytes)
                    fillImuAxes(rawAcc, rawGyro, captureAxes)
                    captureWindow.push(captureAxes, dt)?.let { features ->
                        if (hasRunningSignal(features)) {
                            archive?.acceptWindow()
                            examples += RawSpeedExample(features, speedMps)
                        } else {
                            archive?.resetWindow()
                        }
                    }
                    if (!timedCase && examples.size >= RAW_WINDOWS_PER_CASE) finishExercise(selected)
                }
            } catch (_: ImuTrainingStorageException) {
                cancel(localized("원시 기록을 저장하지 못해 학습을 중단했습니다.", "Training stopped because the raw recording could not be saved."))
            }
        }

        predictions.incline = if (case != null) captureIncline else treadmillIncline
        predictions.push(rawAcc, rawGyro, dt)
    }

    private fun finishExercise(selected: RawSpeedCase) {
        val minimum = when {
            timedCase -> 2
            gradeCaptureStep == null -> MIN_RAW_WINDOWS_PER_CASE
            else -> SUFFICIENT_TRAINING_WINDOWS
        }
        if (examples.size < minimum) {
            cancel(localized("운동 신호를 충분히 받지 못했습니다. 같은 조건으로 다시 시도하세요.", "Insufficient motion data. Try again at the same settings."))
            return
        }
        val sessionId = archive?.close(publish = true)
        archive = null
        if (purpose == TreadmillCapture.Validation) {
            if (sessionId != null) savedExercises++
            cancel(if (sessionId == null) localized("검증 기록을 저장하지 못했습니다.", "Could not save the validation recording.") else localized("${selected.title} 검증 기록을 저장했습니다.", "Saved validation recording for ${selected.title}."))
            sessionId?.let(onValidationSaved)
            return
        }
        if (!timedCase || examples.size >= MIN_RAW_WINDOWS_PER_CASE) saveExamples(selected)
        if (sessionId != null) savedExercises++
        cancel(localized("${selected.title} 기록을 저장했습니다.", "Saved ${selected.title}."))
        sessionId?.let(onExerciseSaved)
    }

    private fun saveExamples(selected: RawSpeedCase) {
        val pending = programExamples
        if (pending != null) {
            pending[selected] = examples.toList()
        } else {
            storage.saveRawSpeedCase(selected, mapOf(SpeedInput.RAW to examples))
            completed += selected
        }
    }

    fun state(now: Long): ImuTrainingState {
        if (learningRest && now >= deadline) cancel(localized("10초 연속 정지 상태를 확인하지 못했습니다. 다시 시도하세요.", "Could not detect 10 continuous seconds at rest. Try again."))
        // Give queued packets time to deliver their last samples before closing the scheduled minute.
        case?.takeIf { now >= deadline + 250L }?.let { selected ->
            try {
                finishExercise(selected)
            } catch (_: ImuTrainingStorageException) {
                cancel(localized("원시 기록을 저장하지 못해 학습을 중단했습니다.", "Training stopped because the raw recording could not be saved."))
            }
        }
        val preparing = case != null && now < captureAt
        val seconds = when {
            preparing -> ((captureAt - now + 999) / 1_000).toInt()
            case != null -> ((deadline - now + 999).coerceAtLeast(0) / 1_000).toInt()
            learningRest -> ceil(REST_TRAINING_SECONDS - rest.seconds - 1e-9).toInt().coerceAtLeast(0)
            else -> 0
        }
        return ImuTrainingState(
            completed = completed - RawSpeedCase.stationary,
            activeCase = case,
            learningRest = learningRest,
            restLearned = RawSpeedCase.stationary in completed,
            preparing = preparing,
            seconds = seconds,
            message = message,
            treadmillNeuralReady = modelReady,
            treadmillIncline = predictions.incline,
            treadmillMotion = motion,
            motionCounts = learnedMotion.mapValues { it.value.size },
            motionDetectorReady = predictions.classifier != null,
            detectedMotion = predictions.detectedMotion,
        )
    }
}

internal const val ACC_SCALE = PodProtocol.ACC_G_PER_LSB * AccelCalibrator.G
internal val GYRO_SCALE = toRadians(PodProtocol.GYRO_DPS_PER_LSB)

internal fun ShortArray.gyroLsb(offset: Int) = Vec3(this[offset].toDouble(), this[offset + 1].toDouble(), this[offset + 2].toDouble())

internal fun ShortArray.accelLsb(offset: Int) = gyroLsb(offset + 3)

internal fun fillImuAxes(acc: Vec3, gyro: Vec3, values: DoubleArray) {
    values[0] = gyro.x
    values[1] = gyro.y
    values[2] = gyro.z
    values[3] = acc.x
    values[4] = acc.y
    values[5] = acc.z
}

internal data class SpeedCorrections(val gyro: Vec3?, val accel: AccelCalibration?, val gyroCalibration: GyroCalibration?) {
    fun available(input: SpeedInput) = when (input) {
        SpeedInput.RAW -> true
        SpeedInput.PARTIAL -> gyro != null
        SpeedInput.FULL, SpeedInput.HISTORY -> gyro != null && accel != null && gyroCalibration != null
    }

    fun fill(input: SpeedInput, rawAcc: Vec3, rawGyro: Vec3, values: DoubleArray) {
        val rate = if (input == SpeedInput.RAW) rawGyro else {
            val centered = rawGyro - checkNotNull(gyro) * (1.0 / GYRO_SCALE)
            if (input.needsFullCalibration) checkNotNull(gyroCalibration).correctRate(centered) else centered
        }
        val acc = if (input.needsFullCalibration) {
            checkNotNull(accel).apply(rawAcc * ACC_SCALE) * (1.0 / ACC_SCALE)
        } else rawAcc
        fillImuAxes(acc, rate, values)
    }
}

internal class HistorySpeedFeatures(updateSeconds: Double = HISTORY_WINDOW_SECONDS) {
    private val windows = HistorySpeedWindows(updateSeconds)
    private val raw = DoubleArray(6)
    private val corrected = DoubleArray(6)

    fun push(corrections: SpeedCorrections, rawAcc: Vec3, rawGyro: Vec3, dt: Double): DoubleArray? {
        corrections.fill(SpeedInput.RAW, rawAcc, rawGyro, raw)
        corrections.fill(SpeedInput.FULL, rawAcc, rawGyro, corrected)
        return windows.push(raw, corrected, dt)
    }

    fun reset() = windows.reset()
}
