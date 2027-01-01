package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import android.os.SystemClock
import com.openrunpod.algo.HeartRateReading
import com.openrunpod.algo.OdrEstimator
import com.openrunpod.algo.Stride
import com.openrunpod.algo.StairElevation
import com.openrunpod.algo.StairMeasurement
import com.openrunpod.algo.StrideEstimator
import com.openrunpod.data.STAIR_ACTIVITY_SOURCE
import com.openrunpod.data.OUTDOOR_TRAINING_SOURCE
import com.openrunpod.data.Prefs
import com.openrunpod.data.RunningSample
import com.openrunpod.data.SessionRecorder
import com.openrunpod.data.TREADMILL_PROGRAM_ACTIVITY_SOURCE
import com.openrunpod.data.SessionReplay
import com.openrunpod.data.SessionStore
import com.openrunpod.data.TrainingFoot
import com.openrunpod.ml.ImuMetricExample
import com.openrunpod.ml.MotionLabel
import com.openrunpod.ml.NeuralSpeedModel
import com.openrunpod.ml.RawSpeedWindow
import com.openrunpod.ml.NeuralStrideModel
import com.openrunpod.ml.TreadmillIncline
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.ml.SpeedInput
import com.openrunpod.protocol.ImuConverter
import com.openrunpod.protocol.PodProtocol
import com.openrunpod.protocol.RawImuSample
import com.openrunpod.protocol.StreamPacket
import com.openrunpod.protocol.latestRawSamples
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.util.concurrent.Executors


/**
 * BLE packets → ODR estimation → ZUPT stride analysis → calibration and ML inference → recording.
 * A single thread processes events in order, so internal state needs no locks.
 */
class SpeedPipeline internal constructor(
    private val store: SessionStore,
    private val prefs: Prefs,
    private val openTemporalAsset: (() -> InputStream)? = null,
    private val loadMambaE23: (() -> MambaE23Model)? = null,
    private val loadGait: (() -> GaitModel)? = null,
    private val onTreadmillProgramStep: () -> Unit = {},
) {
    /** AppGraph wires up stage change sounds and other callbacks on the pipeline thread. */

    /** Report the result of each calibration program, including any failure message. */

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "pipeline") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + worker)
    private val gait = GaitMonitor(scope, ::publish)
    private val gaitConnection = java.util.concurrent.atomic.AtomicLong()
    private class Packet(val bytes: ByteArray, val receivedAtMs: Long, val connection: Long)

    private val inbox = Channel<Packet>(Channel.UNLIMITED)
    private val imuTrainer = createImuTraining(
        prefs,
        store,
        onValidationSaved = { id ->
            if (programJob != null) programSessionIds += id else scheduleCutoffEvaluation()
        },
        onExerciseSaved = { id ->
            if (programJob != null) {
                programSessionIds += id
                programNeedsRetrain = true
            } else {
                scheduleCutoffEvaluation()
                refreshModelAfterCapture()
            }
        },
    )
    private val mutableImuTraining = MutableStateFlow(imuTrainer.state(0L))
    internal val imuTraining = mutableImuTraining.asStateFlow()
    private var programJob: Job? = null
    private var programNeedsRetrain = false
    private val programSessionIds = mutableListOf<String>()
    private data class ProgramStopRequest(val endedAt: Long, val save: Boolean)
    private var programStop: ProgramStopRequest? = null
    private var pendingProgramPrompt: CompletableDeferred<Boolean?>? = null
    private val mutableProgramStopPrompt = MutableStateFlow(false)
    internal val programStopPrompt = mutableProgramStopPrompt.asStateFlow()
    private val mutableProgramUpload = MutableStateFlow<String?>(null)
    internal val programUpload = mutableProgramUpload.asStateFlow()
    internal fun dismissProgramUpload(id: String) {
        mutableProgramUpload.compareAndSet(id, null)
    }
    private var programFinalizing = false
    private val mutableProgramRunning = MutableStateFlow(false)
    internal val programRunning = mutableProgramRunning.asStateFlow()
    private val mutableProgramProgress = MutableStateFlow<TreadmillProgramProgress?>(null)
    internal val programProgress = mutableProgramProgress.asStateFlow()
    private val modelRestore: Job
    private var retrainingImu = false
    private val workoutTraining = WorkoutTargetTraining(store, prefs::markWorkoutTrainingSelected)
    private class WorkoutCapture(
        val runId: String,
        val started: Long,
        val recorder: SessionRecorder,
        val localInterval: Boolean,
        val deckAngle: Double,
        var incline: TreadmillIncline?,
        val programActivity: Boolean = false,
    ) {
        var frozen = false
        var hasSamples = false
    }
    private var workoutCapture: WorkoutCapture? = null
    private var workoutSpeedModel: NeuralSpeedModel? = null
    private val workoutSpeedWindow = RawSpeedWindow()
    private val workoutSpeedAxes = DoubleArray(6)
    private var workoutSpeed: Double? = null

    internal fun startWorkoutRaw(
        runId: String, name: String, timestamp: Long, elapsed: Long, localInterval: Boolean, treadmillGradePct: Double?,
    ) {
        scope.launch { openWorkoutCapture(runId, name, timestamp, elapsed, localInterval, treadmillGradePct) }
    }

    private fun openWorkoutCapture(
        runId: String, name: String, timestamp: Long, elapsed: Long, localInterval: Boolean, treadmillGradePct: Double?,
        programActivity: Boolean = false,
        stairs: StairCapture? = null,
    ): WorkoutCapture {
        check(workoutCapture == null) { localized("이미 진행 중인 워크아웃이 있습니다.", "A workout is already in progress.") }
        val dir = store.newSessionDir(if (programActivity) "program_$runId" else "workout_$runId")
        val deckAngle = prefs.settings.value.measurement.deckAngleDegrees
        val incline = treadmillGradePct?.let { TreadmillIncline(deckAngle, it) }
        val meta = buildMap {
            put("source", when {
                stairs != null -> STAIR_ACTIVITY_SOURCE
                programActivity -> TREADMILL_PROGRAM_ACTIVITY_SOURCE
                else -> OUTDOOR_TRAINING_SOURCE
            })
            stairs?.let {
                put("activity_type", "StairStepper")
                put("stair_mode", if (it.stepmillHeightM == null) "stairs" else "stepmill")
                it.stepmillHeightM?.let { height -> put("step_height_m", height.toString()) }
            }
            if (!programActivity) put("workout_id", runId)
            put("local_interval", localInterval.toString())
            put("recording_started_at_ms", timestamp.toString())
            put("odr_hz_at_start", odr.odrHz.toString())
            put("protocol_version", PodProtocol.VERSION.toString())
            if (localInterval || incline != null) put("initial_incline_degrees", deckAngle.toString())
            incline?.let { put("treadmill_grade_pct", it.settingPct.toString()) }
        }
        File(dir, "name.txt").writeText(name.lineSequence().firstOrNull().orEmpty().take(80))
        if (incline != null) File(dir, "workout_incline.csv").writeText("elapsed_ms,treadmill_grade_pct\n0,${incline.settingPct}\n")
        val capture = WorkoutCapture(runId, elapsed, SessionRecorder(dir, meta), localInterval, deckAngle, incline, programActivity)
        if (localInterval || programActivity) resetTemporal()
        workoutCapture = capture
        publish()
        return capture
    }

    internal fun updateWorkoutGrade(runId: String, elapsed: Long, gradePct: Double) {
        scope.launch {
            val capture = workoutCapture?.takeIf { it.runId == runId && !it.frozen } ?: return@launch
            val incline = capture.incline ?: return@launch
            capture.incline = incline.copy(settingPct = gradePct)
            File(capture.recorder.dir, "workout_incline.csv").appendText("${elapsed - capture.started},$gradePct\n")
        }
    }

    internal fun updateWorkoutTarget(runId: String, elapsed: Long, speedMps: Double?) {
        scope.launch {
            val capture = workoutCapture?.takeIf { it.runId == runId } ?: return@launch
            File(capture.recorder.dir, WORKOUT_TARGETS).appendText("${elapsed - capture.started},${speedMps ?: ""}\n")
        }
    }

    internal fun freezeWorkoutRaw(runId: String) {
        scope.launch {
            workoutCapture?.takeIf { it.runId == runId }?.frozen = true
        }
    }

    internal fun finishWorkoutRaw(runId: String, elapsed: Long, save: Boolean): Deferred<Unit> = scope.async {
        val capture = checkNotNull(workoutCapture?.takeIf { it.runId == runId }) {
            localized("풋팟 원시 기록을 찾을 수 없습니다.", "Raw pod recording not found.")
        }
        closeWorkoutCapture(capture, elapsed, save)
    }

    private fun closeWorkoutCapture(capture: WorkoutCapture, elapsed: Long, save: Boolean) {
        workoutCapture = null
        if (capture.localInterval || capture.programActivity) resetTemporal()
        try {
            capture.recorder.close()
            if (save) {
                val duration = elapsed - capture.started
                val targets = File(capture.recorder.dir, WORKOUT_TARGETS)
                if (targets.isFile) targets.appendText("$duration,\n")
                capture.recorder.finishTiming(duration)
            } else {
                check(capture.recorder.dir.deleteRecursively()) { localized("풋팟 원시 기록을 삭제하지 못했습니다.", "Could not delete the raw pod recording.") }
            }
        } finally {
            publish()
        }
    }

    internal suspend fun useWorkoutTargets(id: String, grade: Double?, angle: Double?): String {
        modelRestore.join()
        return withContext(worker) {
            check(programJob == null && workoutCapture == null && !imuTrainer.busy && !retrainingImu) {
                localized("진행 중인 기록이나 학습을 종료한 뒤 시작하세요.", "Finish recording or training before starting.")
            }
            retrainingImu = true
            try {
                val count = withContext(Dispatchers.IO) { workoutTraining.useWorkoutTargets(id, grade, angle) }
                val (archived, motion) = withContext(Dispatchers.IO) {
                    ArchivedImuTraining.load(store) to MotionTrainingData.load(store)
                }
                applyArchivedTraining(archived, motion)
                restoreWorkoutSpeedModel()
                scheduleCutoffEvaluation().join()
                localized("인터벌 학습 기록 ${count}개 추가 · 저장된 기록으로 재학습 완료", "Added $count interval recordings and retrained from saved data.")
            } finally {
                retrainingImu = false
            }
        }
    }

    private suspend fun restoreWorkoutSpeedModel() {
        val rows = withContext(Dispatchers.IO) { workoutTraining.loadWorkoutTargets() }
        workoutSpeedModel = withContext(Dispatchers.Default) { WorkoutTargetTraining.fit(rows) { ensureActive() } }
        workoutSpeedWindow.reset()
        workoutSpeed = null
    }

    internal suspend fun reloadWorkoutSpeedModel() {
        modelRestore.join()
        withContext(worker) {
            restoreWorkoutSpeedModel()
            publish()
        }
    }

    private val trainedTemporal = android.util.AtomicFile(File(store.root, "treadmill-temporal-personal-v1.bin"))
    private var temporalModel: TemporalTreadmillModel? = null
    private val cutoffEvaluator = TreadmillCutoffEvaluation(store)
    private var cutoffJob: Job? = null
    private var cutoffs = TreadmillCutoffs.decode(prefs.temporalCutoffConfig) ?: TreadmillCutoffs()
    private val mutableCutoffStatus = MutableStateFlow("")
    internal val cutoffStatus = mutableCutoffStatus.asStateFlow()
    private data class TemporalPrediction(
        val value: TemporalEstimate,
        val angle: Double,
        val receivedAt: Long,
    )
    private var temporalPrediction: TemporalPrediction? = null

    private fun cutoffSummary(detail: String): String {
        fun range(rule: CutoffRule) = if (rule.stopKmh == 0.0) localized("보정 끔", "Correction off")
            else "${rule.startKmh}~${rule.stopKmh} km/h"
        val high = cutoffs.highSpeed?.let { localized("${it.onsetKmh} km/h부터", "From ${it.onsetKmh} km/h") } ?: localized("끔", "Off")
        return localized("$detail · 속도 ${range(cutoffs.speed)} · 경사 ${range(cutoffs.grade)} · 고속 보정 $high", "$detail · Speed ${range(cutoffs.speed)} · Grade ${range(cutoffs.grade)} · High-speed correction $high")
    }

    private fun scheduleCutoffEvaluation(): Job {
        cutoffJob?.cancel()
        return scope.launch {
            modelRestore.join()
            if (mambaE23 != null) return@launch
            val model = temporalModel ?: return@launch
            mutableCutoffStatus.value = cutoffSummary(localized("보정 기준 평가 중", "Evaluating correction thresholds"))
            try {
                val result = withContext(Dispatchers.Default) { cutoffEvaluator.evaluate(model, cutoffs) }
                if (cutoffs != result.cutoffs) {
                    cutoffs = result.cutoffs
                    prefs.temporalCutoffConfig = cutoffs.encode()
                    temporalPrediction = null
                }
                mutableCutoffStatus.value = cutoffSummary(result.detail)
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                mutableCutoffStatus.value = cutoffSummary(localized("보정 기준 평가 실패", "Could not evaluate correction thresholds"))
            }
        }.also { cutoffJob = it }
    }

    private val modelAccess = Mutex()
    private var mambaE23: MambaE23Model? = null
    private var mambaE23Window: MambaE23Model.WindowBuffer? = null
    private var mambaE23Job: Job? = null
    private var modelLoadFinished = false
    private var inferenceFailed = false
    private var streamInterrupted = false
    private var streamTimeout: Job? = null

    // The last packet may be followed by silence even while the transport stays connected.
    private fun watchStreamTimeout() {
        if (streamTimeout?.isActive == true) return
        streamTimeout = scope.launch {
            while (true) {
                val remaining = STALE_MS - (SystemClock.elapsedRealtime() - lastPacketAt)
                if (remaining <= 0) break
                delay(remaining)
            }
            resetTemporal(interrupted = true)
            clearLiveWindows()
            lastImuReceivedAtMs = null
            publish()
        }
    }

    private fun pushMambaE23(axes: ShortArray, offset: Int, dt: Double, angle: Double, receivedAt: Long) {
        val model = mambaE23 ?: return
        val window = mambaE23Window ?: return
        val input = window.push(axes, offset, dt) ?: return
        val observation = window.observation(input, receivedAt)
        if (mambaE23Job?.isCompleted == false) return
        mambaE23Job = scope.launch {
            val result = withContext(Dispatchers.Default) {
                runCatching { model.predict(observation) }
                    .onFailure { android.util.Log.e("OpenRunPodModel", "P121+E23-B4 predict failed", it) }
                    .getOrNull()
            }
            inferenceFailed = result == null
            streamInterrupted = false
            temporalPrediction = result?.let { TemporalPrediction(it, angle, receivedAt) }
            publish()
        }
    }

    private fun resetTemporal(interrupted: Boolean = false) {
        inferenceFailed = false
        streamInterrupted = interrupted
        mambaE23Job?.cancel()
        mambaE23Window?.reset()
        temporalPrediction = null
    }

    private val _state =
        MutableStateFlow(
            LiveState(
                odrHz = prefs.lastOdrHz,
            ),
        )
    val state: StateFlow<LiveState> = _state.asStateFlow()

    private var lastImuPublishAt = 0L
    private val mutableRawImuSamples = MutableStateFlow<List<RawImuSample>>(emptyList())
    internal val rawImuSamples = mutableRawImuSamples.asStateFlow()
    private var lastRawImuPublishAt = 0L
    private val odr = OdrEstimator(prefs.lastOdrHz)
    private val estimator = StrideEstimator()
    private class StairCapture(val startedAt: Long, val stepmillHeightM: Double?) {
        val estimator = StrideEstimator(StrideEstimator.Config(maxStrideSec = 3.0, minSwingGyro = 1.5, minLengthM = 0.1))
        @Volatile var elevation = StairElevation(stepmillHeightM = stepmillHeightM)
        @Volatile var measurement: StairMeasurement? = null
    }

    @Volatile private var stairCapture: StairCapture? = null

    internal fun startStairElevation(runId: String, name: String, timestamp: Long, startedAt: Long, stepmillHeightM: Double?) {
        val capture = StairCapture(startedAt, stepmillHeightM)
        stairCapture = capture
        scope.launch {
            openWorkoutCapture(runId, name, timestamp, startedAt, false, null, stairs = capture)
        }
    }

    internal fun stairMeasurement(): StairMeasurement? = stairCapture?.measurement

    internal fun stairElevation(): StairElevation? = stairCapture?.elevation

    internal fun stopStairElevation(): StairElevation? {
        val capture = stairCapture
        stairCapture = null
        return capture?.elevation
    }

    private val conv = ImuConverter()

    private var lastSeq = -1
    private var nextIndex = -1L
    private var lostPackets = 0L
    private var overruns = 0L
    private var strides = 0
    private var lastOdrSave = 0L

    private var lastStrideAt = 0L
    private var lastPacketAt = 0L

    private val recent = ArrayDeque<Stride>()

    init {
        loadGait?.let(gait::start)
        scope.launch { for (packet in inbox) process(packet) }
        modelRestore = scope.launch {
            mambaE23 = withContext(Dispatchers.IO) {
                runCatching { loadMambaE23?.invoke() }
                    .onFailure { android.util.Log.e("OpenRunPodModel", "P121+E23-B4 load failed", it) }
                    .getOrNull()
                    .also { if (it != null) android.util.Log.i("OpenRunPodModel", "P121+E23-B4 replay verified") }
            }
            mambaE23Window = mambaE23?.newWindow()
            modelLoadFinished = true
            publish()
            val (archived, motion) = withContext(Dispatchers.IO) {
                val treadmill = if (prefs.needsReplayMetricUpgrade()) ArchivedImuTraining.load(store) else null
                treadmill to MotionTrainingData.load(store)
            }
            if (archived != null && archived.metricExamples.isNotEmpty()) {
                applyArchivedTraining(archived, motion)
            } else {
                val examples = prefs.loadImuMetricExamples()
                val model = withContext(Dispatchers.Default) {
                    NeuralStrideModel.fitTreadmill(examples.values) { ensureActive() }
                }
                imuTrainer.setModel(model)
                imuTrainer.setMotionExamples(runningMetricExamples(examples), motion.running, motion.other)
                mutableImuTraining.value = imuTrainer.state(SystemClock.elapsedRealtime())
                publish()
            }
            restoreWorkoutSpeedModel()
        }
    }

    internal suspend fun replayTrainingSpeeds(id: String, onPoint: ((SpeedReplayPoint) -> Unit)? = null): TrainingSpeedReplay {
        modelRestore.join()
        return modelAccess.withLock {
            withContext(Dispatchers.IO) {
                val dir = File(store.root, id).canonicalFile
                require(dir.parentFile == store.root.canonicalFile && dir.isDirectory) { localized("기록을 찾을 수 없습니다.", "Recording not found.") }
                val combined = withContext(worker) { mambaE23 }
                ActivityReplayReader.replay(dir, combined, onPoint)
            }
        }
    }

    internal suspend fun canChangeMlModel(): Boolean {
        modelRestore.join()
        return withContext(worker) { modelChangeAllowed() }
    }

    private fun modelChangeAllowed() =
        programJob == null && !retrainingImu && !imuTrainer.busy && workoutCapture == null && stairCapture == null

    /** Keep the active model until a fully verified replacement can be committed. */
    internal suspend fun installMlModel(candidate: MambaE23Model, commit: () -> Unit): Boolean {
        modelRestore.join()
        return modelAccess.withLock {
            withContext(worker) {
                if (!modelChangeAllowed()) return@withContext false
                val previous = mambaE23
                mambaE23Window = null
                try {
                    mambaE23Job?.cancelAndJoin()
                    if (!modelChangeAllowed()) return@withContext false
                    commit()
                    mambaE23 = candidate
                    resetTemporal()
                    mutableCutoffStatus.value = ""
                    publish()
                    true
                } finally {
                    mambaE23Window = mambaE23?.newWindow()
                    if (mambaE23 === candidate) runCatching { previous?.close() }
                }
            }
        }
    }

    internal suspend fun restoreBaseTemporalModel(): String {
        modelRestore.join()
        return withContext(worker) {
            check(programJob == null && !retrainingImu && !imuTrainer.busy && workoutCapture == null) {
                localized("진행 중인 학습이나 측정을 종료한 뒤 복귀하세요.", "Finish training or measuring before restoring the model.")
            }
            retrainingImu = true
            try {
                val baseModel = withContext(Dispatchers.IO) {
                    requireNotNull(openTemporalAsset) { localized("기초 CNN+GRU 모델을 불러오지 못했습니다.", "Could not load the base CNN+GRU model.") }
                        .invoke().let(TemporalTreadmillModel::read)
                }
                cutoffJob?.cancel()
                cutoffJob?.join()
                trainedTemporal.delete()
                activateTemporalModel(baseModel)
                mutableCutoffStatus.value = cutoffSummary(localized("기초 모델 사용 중", "Using the base model"))
                publish()
                localized("기초 8초 CNN+GRU 모델로 복귀했습니다.", "Restored the base eight-second CNN+GRU model.")
            } finally {
                retrainingImu = false
            }
        }
    }

    private fun activateTemporalModel(model: TemporalTreadmillModel) {
        cutoffEvaluator.clear()
        resetTemporal()
        temporalModel = model
        cutoffs = TreadmillCutoffs()
        prefs.temporalCutoffConfig = null
    }

    internal suspend fun retrainArchivedImu(updateCutoffs: Boolean = true, unlockWorkoutSelection: Boolean = false, fullTemporal: Boolean = false, fromScratch: Boolean = false): String {
        modelRestore.join()
        return withContext(worker) {
            check(programJob == null && !retrainingImu && !imuTrainer.busy && workoutCapture == null) {
                localized("진행 중인 학습이나 측정을 종료한 뒤 재학습하세요.", "Finish training or measuring before retraining.")
            }
            retrainingImu = true
            try {
                val (archived, motion) = withContext(Dispatchers.IO) {
                    ArchivedImuTraining.load(store) to MotionTrainingData.load(store)
                }
                val hasArchived = archived.metricExamples.isNotEmpty() || motion.running.isNotEmpty() || motion.other.isNotEmpty()
                if (!hasArchived) {
                    require(unlockWorkoutSelection && withContext(Dispatchers.IO) { workoutTraining.hasApprovedWorkout() }) {
                        localized("재학습할 원시 IMU 기록이 없습니다.", "No raw IMU recordings available for retraining.")
                    }
                }
                val trained = if (fullTemporal) withContext(Dispatchers.Default) {
                    if (fromScratch) return@withContext TemporalFullTraining.train(store) { ensureActive() }
                    val asset = requireNotNull(openTemporalAsset) { localized("기본 CNN+GRU 모델을 불러오지 못했습니다.", "Could not load the base CNN+GRU model.") }.invoke()
                    val bytes = asset.use { it.readBytes() }
                    TemporalRetraining.train(bytes, store) { ensureActive() }
                } else null
                if (hasArchived) applyArchivedTraining(archived, motion)
                if (trained != null) {
                    val candidate = TemporalTreadmillModel.read(trained.inputStream())
                    cutoffJob?.cancel()
                    cutoffJob?.join()
                    withContext(Dispatchers.IO) { TemporalRetraining.save(trainedTemporal, trained) }
                    activateTemporalModel(candidate)
                }
                if (updateCutoffs) scheduleCutoffEvaluation().join()
                if (unlockWorkoutSelection) {
                    restoreWorkoutSpeedModel()
                    prefs.unlockWorkoutTrainingSelections()
                }
                when {
                    fromScratch -> localized("전면 재학습 완료 · 8초 CNN+GRU 및 보정 반영", "Full retraining complete · Updated eight-second CNN+GRU and corrections")
                    fullTemporal -> localized("미세조정 완료 · 8초 CNN+GRU 및 보정 기준 반영", "Fine-tuning complete · Updated eight-second CNN+GRU and thresholds")
                    else -> localized("보정 학습 완료 · 저장된 기록 반영", "Correction training complete · Saved recordings applied")
                }
            } finally {
                retrainingImu = false
            }
        }
    }

    private suspend fun applyArchivedTraining(archived: ArchivedImuTraining, motion: MotionTrainingData) {
        val fitted = withContext(Dispatchers.Default) {
            NeuralStrideModel.fitTreadmill(archived.metricExamples.values) { ensureActive() }
        }
        if (fitted != null) {
            withContext(Dispatchers.IO) { prefs.replaceArchivedTraining(archived.speedCases, archived.metricExamples) }
            imuTrainer.restoreCases(archived.speedCases.getValue(SpeedInput.RAW).keys)
            imuTrainer.setModel(fitted)
        } else if (!imuTrainer.modelReady) {
            val saved = prefs.loadImuMetricExamples()
            imuTrainer.setModel(withContext(Dispatchers.Default) {
                NeuralStrideModel.fitTreadmill(saved.values) { ensureActive() }
            })
        }
        val records = archived.metricExamples.ifEmpty { prefs.loadImuMetricExamples() }
        imuTrainer.setMotionExamples(runningMetricExamples(records), motion.running, motion.other)
        mutableImuTraining.value = imuTrainer.state(SystemClock.elapsedRealtime())
        publish()
    }

    private fun runningMetricExamples(records: Map<String, ImuMetricExample>) =
        records.filterKeys { id -> !ImuTrainingRecording.isWalking(File(store.root, id)) }.values

    private fun refreshModelAfterCapture() = scope.launch {
        runCatching { retrainArchivedImu(updateCutoffs = false) }.exceptionOrNull()?.let {
            if (it is CancellationException) throw it
        }
    }

    /** Called on the BLE callback thread. Enqueue a copy and return immediately. */
    fun submit(bytes: ByteArray) {
        inbox.trySend(Packet(bytes.copyOf(), SystemClock.elapsedRealtime(), gaitConnection.get()))
    }

    private var lastImuReceivedAtMs: Long? = null

    fun onConnectionReset(): Job {
        gaitConnection.incrementAndGet()
        return scope.launch {
            gait.reset()
            resetTemporal()
            workoutSpeedWindow.reset()
            workoutSpeed = null
            lastImuReceivedAtMs = null
            imuTrainer.cancel(localized("포드 연결이 끊겼습니다. 다시 연결한 뒤 시작하세요.", "Pod disconnected. Reconnect and start again."))
            programJob?.cancel()
            imuTrainer.interrupt(disconnected = true)
            mutableImuTraining.value = imuTrainer.state(SystemClock.elapsedRealtime())
            lastSeq = -1
            nextIndex = -1
            streamTimeout?.cancel()
            estimator.reset()
            stairCapture?.let {
                it.estimator.reset()
                it.measurement = null
            }
            clearLiveWindows()
            lastImuPublishAt = 0L
            lastRawImuPublishAt = 0L
            mutableRawImuSamples.value = emptyList()
            publish()
        }
    }

    internal fun startTreadmillProgram(
        steps: List<TreadmillProgramStep>, foot: TrainingFoot, purpose: TreadmillCapture, completedCount: Int,
        finishSteps: List<TreadmillFinishStep>, gradeCaptureId: String?, gradePlanKey: String?, referenceSpeed: Double?,
        runningOptions: RunningProgramOptions?,
    ) = scope.launch {
        modelRestore.join()
        if (steps.isEmpty() || !canStartImuTraining()) return@launch
        programJob = currentCoroutineContext()[Job]
        programSessionIds.clear()
        programNeedsRetrain = false
        programStop = null
        pendingProgramPrompt = null
        mutableProgramStopPrompt.value = false
        programFinalizing = false
        imuTrainer.beginProgram()
        val total = completedCount + steps.size + finishSteps.size
        val walkingStart = steps.first().durationSeconds != null ||
            (purpose == TreadmillCapture.Training && steps.first().target in treadmillWalkingStart)
        val initialProgress = TreadmillProgramProgress(
            completedCount, total, PROGRAM_WARMUP_SECONDS.takeUnless { walkingStart }, walkingStart,
            steps = steps.toList(), finishSteps = finishSteps.toList(), previouslyCompleted = completedCount,
        )
        mutableProgramProgress.value = initialProgress.copy(restPreparing = true)
        mutableProgramRunning.value = true
        var finished = false
        var activity: WorkoutCapture? = null
        var activityError: String? = null
        try {
            cutoffJob?.cancelAndJoin()
            if (!prepareStationaryTraining()) return@launch
            val now = SystemClock.elapsedRealtime()
            if (!requireRecentImu(now)) return@launch
            mutableProgramProgress.value = initialProgress
            val timestamp = System.currentTimeMillis()
            val gradeCapture = if (gradePlanKey != null && referenceSpeed != null)
                GradeCaptureContext(gradeCaptureId ?: timestamp.toString(), gradePlanKey, referenceSpeed) else null
            val title = when {
                steps.first().walkingOnly -> localized("트레드밀 걷기 학습", "Treadmill walk")
                walkingStart -> localized("트레드밀 런닝 학습", "Treadmill run")
                else -> localized("트레드밀 런닝 학습 · 웜업", "Treadmill run · Warmup")
            }
            activity = openWorkoutCapture(timestamp.toString(), title, timestamp,
                now, localInterval = false, treadmillGradePct = treadmillWarmup.grade, programActivity = true)
            if (runningOptions != null) prefs.lastRunningProgramOptions = runningOptions
            if (!walkingStart) {
                File(activity.recorder.dir, WORKOUT_TARGETS).writeText("0,${treadmillWarmup.speed / 3.6}\n")
                val warmupEnd = now + PROGRAM_WARMUP_SECONDS * 1_000L
                onTreadmillProgramStep()
                while (true) {
                    val now = SystemClock.elapsedRealtime()
                    if (!requireRecentImu(now)) return@launch
                    val remaining = warmupEnd - now
                    if (remaining <= 0) break
                    mutableProgramProgress.value = initialProgress.copy(warmupSeconds = ((remaining + 999) / 1_000).toInt())
                    delay(minOf(remaining, 200L))
                }
                mutableProgramProgress.value = initialProgress.copy(warmupSeconds = null)
            }
            for ((index, step) in steps.withIndex()) {
                val case = step.target
                val gradeStep = if (gradeCapture != null) {
                    GradeCaptureStep(gradeCapture, checkNotNull(step.gradeStepIndex), checkNotNull(step.role))
                } else null
                val now = SystemClock.elapsedRealtime()
                if (!requireRecentImu(now)) return@launch
                val saved = imuTrainer.savedExercises
                val elapsed = if (walkingStart && index == 0) 0L else now - activity.started
                recordTreadmillProgramTarget(activity, elapsed, case)
                val stagePurpose = if (step.role?.isEvaluation == true) TreadmillCapture.Validation else purpose
                imuTrainer.startCase(
                    case, now, foot, stagePurpose,
                    when {
                        step.isStride -> TreadmillGait.Running
                        step.walkingOnly -> TreadmillGait.Walking
                        step.durationSeconds != null -> treadmillProgramGait(case, TreadmillCapture.Training)
                        else -> treadmillProgramGait(case, stagePurpose)
                    }, gradeStep, step.durationSeconds,
                    treadmillProgramId = activity.recorder.dir.name,
                )
                mutableImuTraining.value = imuTrainer.state(now)
                mutableProgramProgress.value = initialProgress.copy(
                    completed = completedCount + index, warmupSeconds = null, gradeRole = step.role,
                )
                onTreadmillProgramStep()
                monitorImuTraining()
                if (imuTrainer.savedExercises == saved && step.durationSeconds == null) return@launch
                mutableProgramProgress.value = initialProgress.copy(completed = completedCount + index + 1, warmupSeconds = null)
            }
            for ((index, step) in finishSteps.withIndex()) {
                val start = SystemClock.elapsedRealtime()
                if (!requireRecentImu(start)) return@launch
                recordTreadmillProgramTarget(activity, start - activity.started, step.target)
                onTreadmillProgramStep()
                while (true) {
                    val now = SystemClock.elapsedRealtime()
                    if (!requireRecentImu(now)) return@launch
                    val remaining = start + step.seconds * 1_000L - now
                    if (remaining <= 0) break
                    mutableProgramProgress.value = initialProgress.copy(
                        completed = completedCount + steps.size + index,
                        warmupSeconds = null,
                        finishStep = step,
                        finishSeconds = ((remaining + 999) / 1_000).toInt(),
                    )
                    delay(minOf(remaining, 200L))
                }
            }
            finished = true
        } catch (failure: IOException) {
            activityError = localized("전체 활동 저장 오류 · ${failure.localizedMessage.orEmpty()}", "Could not save the activity · ${failure.localizedMessage.orEmpty()}")
        } finally {
            withContext(NonCancellable) {
                programFinalizing = true
                val stop = programStop
                val ended = stop?.endedAt ?: SystemClock.elapsedRealtime()
                activity?.frozen = true
                imuTrainer.cancel(localized("프로그램 학습을 중단했습니다.", "Training program stopped."))
                mutableImuTraining.value = imuTrainer.state(ended)
                val save = stop?.save ?: pendingProgramPrompt?.await() ?: true
                var activitySaved = false
                try {
                    imuTrainer.finishProgram(save)
                } catch (failure: Exception) {
                    activityError = localized("학습 결과 저장 오류 · ${failure.localizedMessage.orEmpty()}", "Could not save training results · ${failure.localizedMessage.orEmpty()}")
                }
                activity?.let { capture ->
                    val keepActivity = save && programSessionIds.isNotEmpty() && capture.hasSamples && ended - capture.started >= 1_000
                    try {
                        closeWorkoutCapture(capture, ended, keepActivity)
                        activitySaved = keepActivity
                        if (keepActivity) mutableProgramUpload.value = capture.recorder.dir.name
                    } catch (failure: Exception) {
                        activityError = localized("전체 활동 저장 오류 · ${failure.localizedMessage.orEmpty()}", "Could not save the activity · ${failure.localizedMessage.orEmpty()}")
                    }
                    if (!save) {
                        for (id in programSessionIds) {
                            val dir = File(store.root, id)
                            if (dir.isDirectory && SessionReplay.meta(dir, "treadmill_program_id") == capture.recorder.dir.name) {
                                if (!dir.deleteRecursively()) activityError = localized("일부 학습 기록을 삭제하지 못했습니다.", "Could not delete some training recordings.")
                            } else if (dir.exists()) {
                                activityError = localized("이번 프로그램의 학습 기록을 확인하지 못했습니다.", "Could not verify recordings for this program.")
                            }
                        }
                    }
                }
                val retrain = save && programNeedsRetrain
                val evaluate = save && programSessionIds.isNotEmpty()
                programNeedsRetrain = false
                programSessionIds.clear()
                programStop = null
                pendingProgramPrompt = null
                mutableProgramStopPrompt.value = false
                programFinalizing = false
                programJob = null
                mutableProgramRunning.value = false
                mutableProgramProgress.value = null
                val current = mutableImuTraining.value
                mutableImuTraining.value = imuTrainer.state(SystemClock.elapsedRealtime()).copy(
                    message = activityError ?: when {
                        !save -> localized("이번 프로그램의 학습 결과를 저장하지 않았습니다.", "Program results discarded.")
                        !activitySaved && !evaluate -> localized("저장된 상세 학습 구간이 없어 전체 활동을 저장하지 않았습니다.", "No training segments were saved. The activity was discarded.")
                        finished && activitySaved -> localized("학습 구간을 저장했습니다. 전체 활동은 기록 → 학습 기록에서 확인하세요.", "Segments saved. View the full workout in History → Training records.")
                        finished -> localized("프로그램의 모든 조건을 저장했습니다.", "Saved all program settings.")
                        activitySaved -> localized("프로그램을 중단했습니다. 수행한 전체 활동을 기록 → 학습 기록에 저장했습니다.", "Program stopped. View the completed activity in History → Training records.")
                        else -> current.message.ifBlank { localized("프로그램 학습을 중단했습니다.", "Training program stopped.") }
                    },
                )
                if (evaluate) scheduleCutoffEvaluation()
                if (retrain) refreshModelAfterCapture()
            }
        }
    }

    private fun recordTreadmillProgramTarget(activity: WorkoutCapture, elapsed: Long, case: RawSpeedCase) {
        activity.incline = TreadmillIncline(activity.deckAngle, case.grade)
        File(activity.recorder.dir, "workout_incline.csv").appendText("$elapsed,${case.grade}\n")
        File(activity.recorder.dir, WORKOUT_TARGETS).appendText("$elapsed,${case.speed / 3.6}\n")
    }

    internal fun setTreadmillProgramGait(gait: TreadmillGait) {
        scope.launch {
            if (programJob != null) imuTrainer.setPreparingGait(SystemClock.elapsedRealtime(), gait)
        }
    }

    internal fun requestTreadmillProgramStop() = scope.launch {
        if (programJob == null || pendingProgramPrompt != null || programStop != null || programFinalizing) return@launch
        pendingProgramPrompt = CompletableDeferred()
        mutableProgramStopPrompt.value = true
    }

    // null means continue; true saves the results and false discards this program.
    internal fun resolveTreadmillProgramStop(save: Boolean?) = scope.launch {
        val prompt = pendingProgramPrompt ?: return@launch
        val job = programJob ?: return@launch
        pendingProgramPrompt = null
        mutableProgramStopPrompt.value = false
        if (save != null && !programFinalizing) {
            val ended = SystemClock.elapsedRealtime()
            programStop = ProgramStopRequest(ended, save)
            workoutCapture?.takeIf { it.programActivity }?.frozen = true
            if (save) imuTrainer.finishCurrentProgramStep()
            imuTrainer.cancel(localized("프로그램 학습을 중단했습니다.", "Training program stopped."))
            mutableImuTraining.value = imuTrainer.state(ended)
            job.cancel()
        }
        prompt.complete(save)
    }

    private suspend fun prepareStationaryTraining(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!requireRecentImu(now)) return false
        val previous = imuTrainer.savedRestCaptures
        imuTrainer.startRest(now)
        mutableImuTraining.value = imuTrainer.state(now)
        monitorImuTraining()
        return imuTrainer.savedRestCaptures > previous
    }

    private suspend fun monitorImuTraining() {
        while (imuTrainer.busy) {
            delay(200)
            mutableImuTraining.value = imuTrainer.state(SystemClock.elapsedRealtime())
        }
    }

    private fun canStartImuTraining(): Boolean {
        if (retrainingImu) {
            mutableImuTraining.value = imuTrainer.state(SystemClock.elapsedRealtime()).copy(message = localized("기록 재학습이 끝난 뒤 시작하세요.", "Wait for retraining to finish before starting."))
            return false
        }
        if (imuTrainer.busy || programJob != null) return false
        if (workoutCapture != null || stairCapture != null) {
            mutableImuTraining.value = imuTrainer.state(SystemClock.elapsedRealtime()).copy(
                message = localized("진행 중인 측정이나 보정을 종료한 뒤 시작하세요.", "Finish the current measurement or calibration first."),
            )
            return false
        }
        return true
    }

    private fun requireRecentImu(now: Long): Boolean {
        if (odr.unsupportedRate != null) {
            mutableImuTraining.value = imuTrainer.state(now).copy(message = localized("800Hz대 IMU 입력만 지원합니다.", "Only 750–920 Hz IMU input is supported."))
            return false
        }
        if (lastSeq >= 0 && now - lastPacketAt <= 2_500L) return true
        mutableImuTraining.value = imuTrainer.state(now).copy(message = localized("포드 데이터 수신을 확인한 뒤 다시 시작하세요.", "Check the pod data stream and try again."))
        return false
    }

    /** Clear the display window to prevent stale readings after a stop or disconnect. */
    private fun clearLiveWindows() {
        recent.clear()
    }

    fun submitHeartRate(reading: HeartRateReading) =
        scope.launch {
            workoutCapture?.takeIf { it.programActivity && !it.frozen && reading.elapsedMs >= it.started }?.let {
                it.recorder.writeHeartRate(reading.timestampMs, reading.elapsedMs - it.started, reading.bpm, reading.sensorContact)
            }
        }

    private fun process(packet: Packet) {
        val p = StreamPacket.parse(packet.bytes) ?: run {
            gait.reset()
            publish()
            return
        }

        // The pod's 32-bit clock wraps every 71 minutes. A long gap can hide multiple wraps.
        // Start a new ODR fit to avoid mixing sync points across wraps. Keep the last estimate.
        val arrivedAt = packet.receivedAtMs
        if (lastPacketAt > 0 && arrivedAt - lastPacketAt > ODR_RESET_GAP_MS) odr.reset()
        lastPacketAt = arrivedAt
        watchStreamTimeout()

        if (lastSeq >= 0) {
            val gap = (p.seq - lastSeq - 1) and 0xFFFF
            if (gap in 1..30000) lostPackets += gap
            if (gap != 0) gait.reset()
        }
        lastSeq = p.seq
        if (p.flags and PodProtocol.FLAG_FIFO_OVERRUN != 0) {
            overruns++
            estimator.reset()
        }
        if (nextIndex >= 0 && p.firstSampleIndex + 1000 < nextIndex) {
            odr.reset() // The pod rebooted and restarted the sample index.
            estimator.reset()
        }

        odr.add(p.syncSampleIndex, p.syncTimeUs)
        val unsupported = odr.unsupportedRate
        if (unsupported != null) {
            gait.reset()
            workoutCapture?.takeIf { !it.frozen }?.let { capture ->
                capture.frozen = true
                File(capture.recorder.dir, "meta.txt").appendText("unsupported_odr_hz=$unsupported\n")
            }
            imuTrainer.cancel(localized("800Hz대 IMU 입력만 지원합니다.", "Only 750–920 Hz IMU input is supported."))
            programJob?.cancel()
            resetTemporal()
            estimator.reset()
            workoutSpeedWindow.reset()
            workoutSpeed = null
            lastImuReceivedAtMs = null
            stairCapture?.measurement = null
            clearLiveWindows()
            mutableImuTraining.value = imuTrainer.state(arrivedAt).copy(message = localized("800Hz대 IMU 입력만 지원합니다.", "Only 750–920 Hz IMU input is supported."))
            publish()
            return
        }

        val dt = odr.dt
        val factoryRaw = p.rawBeforeHardwareOffset()
        val sampleGap = nextIndex >= 0 && p.firstSampleIndex != nextIndex
        val deviceDrop = p.flags and (PodProtocol.FLAG_FIFO_OVERRUN or PodProtocol.FLAG_PACKET_DROP) != 0
        val workout = workoutCapture?.takeIf { !it.frozen && arrivedAt >= it.started }
        workout?.recorder?.writeSync(p.seq, p.flags, p.syncSampleIndex, p.syncTimeUs)
        val stairs = stairCapture
        if (sampleGap || deviceDrop) {
            gait.reset()
            resetTemporal(interrupted = true)
            imuTrainer.interrupt()
            workoutSpeedWindow.reset()
            workoutSpeed = null
            stairs?.let {
                it.estimator.reset()
                it.measurement = null
            }
        }
        val measurement = prefs.settings.value.measurement
        val treadmillIncline = workout?.incline
            ?: TreadmillIncline(measurement.deckAngleDegrees, measurement.displayGrade)
        val temporalAllowed = stairs == null
        if (!temporalAllowed) resetTemporal()
        for (i in 0 until p.sampleCount) {
            val o = i * 6
            val idx = p.firstSampleIndex + i
            val sample = conv.sample(idx, factoryRaw, o)
            val sampleAt = arrivedAt - (p.sampleCount - 1 - i) * dt * 1_000.0
            imuTrainer.push(factoryRaw, o, dt, sampleAt, idx, treadmillIncline, p.firstSampleIndex, packet.bytes)
            if (packet.connection == gaitConnection.get() && PodProtocol.supportsSourceInterval(dt)) {
                gait.push(factoryRaw, o, dt, arrivedAt, imuTrainer.detectedMotion)
            }
            if (temporalAllowed) {
                val deckAngle = workout?.deckAngle ?: treadmillIncline.initialAngleDegrees
                pushMambaE23(factoryRaw, o, dt, deckAngle, arrivedAt)
            }
            if (stairs != null && sampleAt >= stairs.startedAt) {
                stairs.estimator.push(sample, dt)?.let { stride ->
                    val detected = imuTrainer.detectedMotion
                    val motion = if (stairs.stepmillHeightM != null) MotionLabel.StairsUp else detected
                    val previous = stairs.elevation
                    val elevation = previous.add(stride, motion)
                    stairs.elevation = elevation
                    workout?.recorder?.writeStairLabel(stride, (sampleAt - stairs.startedAt).toLong(),
                        detected?.name, elevation.climbedSteps - previous.climbedSteps,
                        elevation.descendedSteps - previous.descendedSteps)
                    val measuredDirection = when {
                        elevation.climbedSteps > previous.climbedSteps -> MotionLabel.StairsUp
                        elevation.descendedSteps > previous.descendedSteps -> MotionLabel.StairsDown
                        else -> null
                    }
                    measuredDirection?.let {
                        stairs.measurement = StairMeasurement(arrivedAt, it, stride.cadenceSpm, elevation.latestStepHeightM)
                    }
                }
            }
            workout?.recorder?.writeRaw(idx, factoryRaw, o)
            if (workoutSpeedModel != null) {
                fillImuAxes(factoryRaw.accelLsb(o), factoryRaw.gyroLsb(o), workoutSpeedAxes)
                workoutSpeedWindow.push(workoutSpeedAxes, dt)?.let { features ->
                    workoutSpeed = workoutSpeedModel?.predict(features)?.takeIf { it in 1.5..9.0 }
                }
            }
            estimator.push(sample, dt)?.let {
                val endElapsed = arrivedAt - ((p.firstSampleIndex + p.sampleCount - 1 - it.endIndex) * dt * 1000).toLong()
                onStride(it, endElapsed)
            }
        }
        if (workout != null && p.sampleCount > 0) {
            workout.hasSamples = true
            workout.recorder.writePacketTiming(p.firstSampleIndex, p.sampleCount, arrivedAt - workout.started, dt * 1000, sampleGap || deviceDrop)
        }
        nextIndex = p.firstSampleIndex + p.sampleCount

        val now = SystemClock.elapsedRealtime()
        if (p.sampleCount > 0 && now - lastRawImuPublishAt >= RAW_IMU_PUBLISH_INTERVAL_MS) {
            mutableRawImuSamples.value = p.latestRawSamples(RAW_IMU_DISPLAY_ROWS)
            lastRawImuPublishAt = now
        }
        val publishImu = p.sampleCount > 0 && now - lastImuPublishAt >= IMU_PUBLISH_INTERVAL_MS
        if (publishImu) {
            lastImuReceivedAtMs = arrivedAt
            mutableImuTraining.value = imuTrainer.state(now)
            lastImuPublishAt = now
        }
        // Clear the last speed and grade when the user stops.
        if (lastStrideAt > 0 && now - lastStrideAt > STALE_MS) {
            clearLiveWindows()
            lastStrideAt = 0
        }
        if (odr.isConverged && now - lastOdrSave > 30_000) {
            prefs.lastOdrHz = odr.odrHz
            lastOdrSave = now
        }
        publish()
    }

    private fun onStride(
        s: Stride,
        endElapsed: Long,
    ) {
        push(recent, s)

        lastStrideAt = SystemClock.elapsedRealtime()

        workoutCapture?.takeIf { !it.frozen && endElapsed - (s.timeSec * 1000).toLong() >= it.started }?.let {
            it.recorder.writeStride(s, null, null)
            val prediction = temporalPrediction?.takeIf { prediction ->
                prediction.receivedAt >= it.started && endElapsed - prediction.receivedAt in 0..STALE_MS
            }
            val speed = prediction?.value?.speedKmh?.div(3.6)
            if ((it.programActivity || it.localInterval) && speed != null &&
                speed.isFinite() && speed > 0 && s.cadenceSpm > 0
            ) {
                it.recorder.writeRunningSample(RunningSample(
                    elapsedMs = endElapsed - it.started, durationSec = s.timeSec, strideLengthM = speed * s.timeSec,
                    cadenceSpm = s.cadenceSpm, speedMps = speed, groundContactMs = s.groundContactMs,
                    gradePct = prediction?.let { estimate -> estimate.value.actualGradePct(estimate.angle) },
                ))
            }
        }
        strides++
    }

    private fun <T> push(
        q: ArrayDeque<T>,
        v: T,
    ) {
        q.addLast(v)
        while (q.size > WINDOW) q.removeFirst()
    }

    private fun publish() {
        val motion = imuTrainer.motion
        val now = SystemClock.elapsedRealtime()
        val temporal = temporalPrediction?.takeIf {
            stairCapture == null &&
                now - it.receivedAt in 0..STALE_MS
        }
        _state.value =
            LiveState(
                n27aMps = null,
                zuptMps = null,
                mlMps = temporal?.value?.speedKmh?.div(3.6),
                workoutTreadmillMps = null,
                mlTemporalSeconds = temporal?.let { 8 },
                mlCollectedSeconds = mambaE23Window?.collectedSeconds ?: 0,
                mlStatus = when {
                    stairCapture != null -> MlReadingStatus.Stairs
                    modelLoadFinished && mambaE23 == null -> MlReadingStatus.Unavailable
                    inferenceFailed -> MlReadingStatus.InferenceFailed
                    temporal != null -> MlReadingStatus.Ready
                    streamInterrupted || temporalPrediction != null -> MlReadingStatus.Interrupted
                    else -> MlReadingStatus.Collecting
                },
                mlSettingGradePct = temporal?.value?.settingGradePct,
                mlGradePct = temporal?.let { it.value.actualGradePct(it.angle) },
                mlCadenceRpm = motion?.cadenceRpm,
                imuReceivedAtMs = lastImuReceivedAtMs,
                cadenceSpm = if (recent.isEmpty()) null else 120.0 * recent.size / recent.sumOf { it.timeSec },
                strides = strides,
                odrHz = odr.odrHz,
                odrConverged = odr.isConverged,
                unsupportedOdrHz = odr.unsupportedRate,
                lostPackets = lostPackets,
                overruns = overruns,
                workoutRawSession = workoutCapture?.recorder?.id,
                gradeRawPct = null,
                gradeSePct = null,
                experimentalGait = gait.title(imuTrainer.detectedMotion),
                experimentalGaitSupport = gait.supportedTitles,
            )
    }

    companion object {
        private const val IMU_PUBLISH_INTERVAL_MS = 40L
        private const val RAW_IMU_PUBLISH_INTERVAL_MS = 100L
        private const val RAW_IMU_DISPLAY_ROWS = 8
        const val WINDOW = 8 // Stride count for the display moving average (about 5–6 seconds)
        const val STALE_MS = 5_000L // Clear the display after this long without a stride.
        const val ODR_RESET_GAP_MS = 30 * 60_000L
    }
}
