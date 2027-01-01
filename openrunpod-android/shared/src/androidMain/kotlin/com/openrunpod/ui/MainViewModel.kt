package com.openrunpod.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.openrunpod.ble.HeartRateClient
import com.openrunpod.ble.PodConnection
import com.openrunpod.data.IntervalsCalendarEntry
import com.openrunpod.data.IntervalsRepository
import com.openrunpod.intervals.IntervalsTrainingController
import com.openrunpod.data.SessionStore
import com.openrunpod.data.SessionSummary
import com.openrunpod.data.TrainingFoot
import com.openrunpod.intervals.LocalIntervals
import com.openrunpod.intervals.LocalIntervalPreset
import com.openrunpod.data.Prefs
import com.openrunpod.pipeline.RunningProgramOptions
import com.openrunpod.pipeline.TreadmillProgramStep
import com.openrunpod.pipeline.TreadmillCapture
import com.openrunpod.pipeline.TreadmillFinishStep
import com.openrunpod.pipeline.TreadmillGait
import com.openrunpod.pipeline.SpeedPipeline
import com.openrunpod.pipeline.MlTrainingCoordinator
import com.openrunpod.pipeline.ActivityRecordReader
import com.openrunpod.pipeline.ActivityRecordResult
import com.openrunpod.pipeline.SpeedReplayPoint
import com.openrunpod.pipeline.WorkoutBlockExclusions
import com.openrunpod.service.SessionCommand
import com.openrunpod.service.SessionLauncher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.roundToInt

actual class MainViewModel internal constructor(
    private val settingsRepository: Prefs,
    private val pipeline: SpeedPipeline,
    private val mlTraining: MlTrainingCoordinator,
    private val connection: PodConnection,
    private val heartRateClient: HeartRateClient,
    private val sessionStore: SessionStore,
    private val intervals: IntervalsRepository,
    private val intervalsTraining: IntervalsTrainingController,
    private val sessionLauncher: SessionLauncher,
) : ViewModel() {
    actual val intervalsConnection = intervals.connection
    internal actual val intervalsWeek = intervalsTraining.week
    internal actual val intervalsRun = intervalsTraining.state
    internal actual fun showIntervalsWeek(offset: Int?) = intervalsTraining.showWeek(offset)
    internal actual fun resolveActivitySave(save: Boolean, uploadAthleteId: String?) =
        intervalsTraining.resolveActivitySave(save, uploadAthleteId)
    internal actual fun setLocalIntervalGrade(runId: String, gradePct: Double) = intervalsTraining.setLocalIntervalGrade(runId, gradePct)
    internal actual fun lastLocalIntervalSpeed() = intervalsTraining.lastLocalSpeed()
    internal actual fun startLocalIntervals(plan: LocalIntervals, preset: LocalIntervalPreset?): String? =
        if (podConnection.value.connected && live.value.unsupportedOdrHz == null && live.value.workoutRawSession == null &&
            !imuTraining.value.busy && !programRunning.value && !workoutTrainingBusy.value
        ) intervalsTraining.startLocalIntervals(plan, preset) else null

    internal actual fun lastLocalIntervalPreset() = settingsRepository.lastLocalIntervalPreset()
    internal actual fun localIntervalDefaults(preset: LocalIntervalPreset?) = settingsRepository.localIntervalDefaults(preset)
    internal actual fun lastStairEstimateHeight() = settingsRepository.lastStairEstimateHeight
    internal actual fun lastRunningProgramOptions() = settingsRepository.lastRunningProgramOptions
    internal actual fun lastStepmillHeightCm() = settingsRepository.lastStepmillHeightCm
    internal actual fun startStairStepper(stepmillHeightCm: Double?): Boolean {
        if (!podConnection.value.connected || live.value.unsupportedOdrHz != null || live.value.workoutRawSession != null ||
            imuTraining.value.busy || programRunning.value || workoutTrainingBusy.value
        ) return false
        if (!intervalsTraining.startStairStepper(stepmillHeightCm?.div(100))) return false
        settingsRepository.lastStairEstimateHeight = stepmillHeightCm == null
        stepmillHeightCm?.let { settingsRepository.lastStepmillHeightCm = it.toString().removeSuffix(".0") }
        return true
    }
    internal actual fun startIntervalsRun(workout: IntervalsCalendarEntry) = intervalsTraining.start(workout)
    internal actual fun previousIntervalsStep() = intervalsTraining.previous()
    internal fun setIntervalsTarget(runId: String, step: Int, target: String) = intervalsTraining.overrideTarget(runId, step, target)
    internal actual fun nextIntervalsStep() = intervalsTraining.next()
    internal actual fun finishIntervalsRun() = intervalsTraining.finish()
    internal actual fun discardIntervalsRun() = intervalsTraining.discard()
    internal actual fun retryIntervalsSave() = intervalsTraining.retrySave()
    internal actual fun uploadIntervalsRun(id: String) = intervalsTraining.upload(id)
    actual val settings = settingsRepository.settings
    actual val live = pipeline.state
    internal actual val podConnection = connection.status
    actual val heartRate = heartRateClient.state
    actual val heartRateScan = heartRateClient.scan

    private val sessionMutex = Mutex()
    private val mutableSessions = MutableStateFlow(SessionsState())
    actual val sessions = mutableSessions.asStateFlow()


    internal actual val imuTraining = pipeline.imuTraining
    internal actual val cutoffStatus = pipeline.cutoffStatus
    internal actual val mlModelInfo = mlTraining.info
    internal actual val mlTrainingStatus = mlTraining.status
    internal actual suspend fun inspectMlTraining() = withContext(Dispatchers.IO) {
        mlTraining.inspect(sessionStore)
    }
    internal actual fun startMlTraining(mode: MlTrainingMode) = mlTraining.start(mode)
    internal actual fun cancelMlTraining() = mlTraining.cancel()
    internal actual val programRunning = pipeline.programRunning
    internal actual val programProgress = pipeline.programProgress
    internal actual val programUpload = pipeline.programUpload
    internal actual fun dismissProgramUpload(id: String) = pipeline.dismissProgramUpload(id)
    internal actual val programStopPrompt = pipeline.programStopPrompt
    internal actual val rawImuSamples = pipeline.rawImuSamples
    internal actual fun startTreadmillProgram(
        steps: List<TreadmillProgramStep>, foot: TrainingFoot, purpose: TreadmillCapture, completedCount: Int,
        finishSteps: List<TreadmillFinishStep>, gradeCaptureId: String?, gradePlanKey: String?, referenceSpeed: Double?,
        runningOptions: RunningProgramOptions?,
    ) = pipeline.startTreadmillProgram(steps, foot, purpose, completedCount, finishSteps,
        gradeCaptureId, gradePlanKey, referenceSpeed, runningOptions)
    internal actual fun setTreadmillProgramGait(gait: TreadmillGait) = pipeline.setTreadmillProgramGait(gait)
    internal actual fun requestTreadmillProgramStop() = pipeline.requestTreadmillProgramStop()
    internal actual fun resolveTreadmillProgramStop(save: Boolean?) = pipeline.resolveTreadmillProgramStop(save)

    private val mutableWorkoutTrainingBusy = MutableStateFlow(false)
    internal val workoutTrainingBusy = mutableWorkoutTrainingBusy.asStateFlow()
    private val mutableWorkoutTrainingId = MutableStateFlow<String?>(null)
    internal val workoutTrainingId = mutableWorkoutTrainingId.asStateFlow()
    private val mutableWorkoutTrainingMessage = MutableStateFlow<String?>(null)
    internal val workoutTrainingMessage = mutableWorkoutTrainingMessage.asStateFlow()

    internal suspend fun previewWorkoutRaw(id: String): List<String> =
        withContext(Dispatchers.IO) { sessionMutex.withLock { sessionStore.previewWorkoutRaw(id) } }

    internal fun useWorkoutTargets(id: String, grade: Double?, angle: Double?) = runTrainingOperation(id) {
        pipeline.useWorkoutTargets(id, grade, angle)
    }

    private fun runTrainingOperation(id: String, train: suspend () -> String) {
        if (!mutableWorkoutTrainingBusy.compareAndSet(expect = false, update = true)) return
        mutableWorkoutTrainingId.value = id
        mutableWorkoutTrainingMessage.value = null
        viewModelScope.launch {
            try {
                sessionMutex.withLock {
                    try {
                        mutableWorkoutTrainingMessage.value = train()
                    } finally {
                        val sessions = withContext(Dispatchers.IO) { sessionStore.list() }
                        mutableSessions.update { it.copy(items = sessions) }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutableWorkoutTrainingMessage.value = localized("학습 처리 실패", "Training failed") +
                " · " + (error.message ?: localized("기록을 확인하세요.", "Check the recording."))
            } finally {
                mutableWorkoutTrainingBusy.value = false
            }
        }
    }

    actual val intervalsSupportsOAuth get() = intervals.supportsOAuth

    actual fun connectIntervalsWithApiKey(athleteId: String, apiKey: String) {
        viewModelScope.launch(Dispatchers.IO) { intervals.connectWithApiKey(athleteId, apiKey) }
    }

    actual fun intervalsAuthorizationUrl(): String? = runCatching { intervals.beginAuthorization() }.getOrNull()

    actual fun intervalsLoginFailedToOpen() = intervals.authorizationFailedToOpen()

    actual fun disconnectIntervals() = intervals.disconnect()

    fun handleIntervalsCallback(url: String?): Boolean {
        if (url == null || !intervals.isCallback(url)) return false
        viewModelScope.launch(Dispatchers.IO) { intervals.completeAuthorization(url) }
        return true
    }

    actual fun uploadSession(id: String) {
        if (id == live.value.workoutRawSession || !beginSessionOperation(SessionOperation.Uploading(id))) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                sessionMutex.withLock {
                    require(id != live.value.workoutRawSession) { localized("기록을 종료한 뒤 업로드하세요.", "Finish recording before uploading.") }
                    intervals.uploadSession(id)
                    val items = sessionStore.list()
                    mutableSessions.update {
                        it.copy(items = items, operation = SessionOperation.Completed(localized("Intervals.icu에 업로드했습니다.", "Uploaded to Intervals.icu.")))
                    }
                }
            } catch (e: CancellationException) {
                clearRunningSessionOperation()
                throw e
            } catch (e: Exception) {
                mutableSessions.update { it.copy(operation = SessionOperation.Failed(localized("업로드 실패: ${e.message}", "Upload failed · ${e.message}"))) }
            }
        }
    }

    actual fun connect() {
        sessionLauncher.start(SessionCommand.Connect)
    }

    internal actual fun connectUsb() = connection.connectUsb { sessionLauncher.start(SessionCommand.ConnectUsb) }

    actual fun disconnect() = connection.disconnect()

    actual fun searchHeartRateDevices() = heartRateClient.startScan()

    actual fun stopHeartRateScan() = heartRateClient.stopScan()

    actual fun connectHeartRate(address: String): Boolean = sessionLauncher.start(SessionCommand.ConnectHeartRate(address))

    actual fun disconnectHeartRate() = heartRateClient.disconnect()

    actual fun adjustGrade(deltaPct: Double) {
        val value = ((settings.value.measurement.displayGrade + deltaPct) * 10).roundToInt() / 10.0
        settingsRepository.setDisplayGrade(value.coerceIn(-5.0, 20.0))
    }

    actual fun setDeckAngleDegrees(v: Double) {
        if (v !in -5.0..5.0) return
        settingsRepository.setDeckAngleDegrees(v)
    }

    /** Rebuild strides.csv from raw.csv using the current algorithm and the original calibration. */
    actual fun replaySession(id: String) {
        if (id == live.value.workoutRawSession || !beginSessionOperation(SessionOperation.Replaying(id))) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                sessionMutex.withLock {
                    val result = sessionStore.replay(id)
                    val message =
                        String.format(
                            java.util.Locale.US,
                            localized("재처리 %s: 걸음 %d, 라벨 %d, ODR %.2f Hz", "Reprocessed %s · %d strides, %d labels, ODR %.2f Hz"),
                            id,
                            result.strides,
                            result.labeled,
                            result.odrHz,
                        )
                    val items = sessionStore.list()
                    mutableSessions.update { it.copy(items = items, operation = SessionOperation.Completed(message)) }
                }
            } catch (e: CancellationException) {
                clearRunningSessionOperation()
                throw e
            } catch (e: Exception) {
                mutableSessions.update { it.copy(operation = SessionOperation.Failed(localized("재처리 실패: ${e.message}", "Reprocessing failed · ${e.message}"))) }
            }
        }
    }

    internal actual suspend fun replayTrainingSpeeds(id: String) =
        sessionMutex.withLock { pipeline.replayTrainingSpeeds(id) }

    private fun activityDirectory(id: String): File {
        val directory = File(sessionStore.root, id).canonicalFile
        require(directory.parentFile == sessionStore.root.canonicalFile && directory.isDirectory) { localized("기록을 찾을 수 없습니다.", "Recording not found.") }
        return directory
    }

    internal actual suspend fun loadActivityRecord(id: String): ActivityRecordResult =
        withContext(Dispatchers.IO) { sessionMutex.withLock { ActivityRecordReader.read(activityDirectory(id)) } }

    internal actual fun replayActivitySpeeds(id: String): Flow<SpeedReplayPoint> = channelFlow {
        val replay = pipeline.replayTrainingSpeeds(id) { point -> trySend(point) }
        if (replay.series.none { series -> series.points.any { it.speedKmh != null } }) {
            error(replay.series.firstOrNull()?.unavailableReason ?: localized("이 기록에서 속도를 계산하지 못했습니다.", "Could not estimate speed for this recording."))
        }
    }.buffer(Channel.UNLIMITED)

    internal actual suspend fun setActivityBlockExcluded(id: String, startMs: Long, excluded: Boolean): Set<Long> =
        withContext(Dispatchers.IO) {
            sessionMutex.withLock {
                check(!mlTrainingStatus.value.busy && !workoutTrainingBusy.value &&
                    sessions.value.operation !is SessionOperation.Retraining) { localized("학습을 종료한 뒤 변경하세요.", "Finish training before making changes.") }
                check(id != live.value.workoutRawSession) { localized("운동을 종료한 뒤 변경하세요.", "Finish the workout before making changes.") }
                WorkoutBlockExclusions.set(activityDirectory(id), startMs, excluded)
            }
        }

    internal actual fun retrainTrainingRecords(fullTemporal: Boolean, fromScratch: Boolean) = updateTrainingModel(localized("재학습", "Retrain")) {
        pipeline.retrainArchivedImu(unlockWorkoutSelection = true, fullTemporal = fullTemporal, fromScratch = fromScratch)
    }

    internal actual fun restoreBaseTrainingModel() = updateTrainingModel(localized("기초 모델 복귀", "Restore base model")) {
        pipeline.restoreBaseTemporalModel()
    }

    private fun updateTrainingModel(action: String, updateModel: suspend () -> String) {
        if (!beginSessionOperation(SessionOperation.Retraining)) return
        viewModelScope.launch {
            try {
                val (message, items) = sessionMutex.withLock {
                    val message = updateModel()
                    message to withContext(Dispatchers.IO) { sessionStore.list() }
                }
                mutableSessions.update { it.copy(items = items, operation = SessionOperation.Completed(message)) }
            } catch (e: CancellationException) {
                clearRunningSessionOperation()
                throw e
            } catch (e: Exception) {
                mutableSessions.update { it.copy(operation = SessionOperation.Failed(localized("$action 실패 · ${e.message}", "$action failed · ${e.message}"))) }
            }
        }
    }



    actual fun refreshSessions() =
        viewModelScope.launch(Dispatchers.IO) {
            try {
                sessionMutex.withLock {
                    val items = sessionStore.list()
                    mutableSessions.update { it.copy(items = items, loaded = true) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Preserve replay and deletion progress when refreshing the session list fails.
                mutableSessions.update {
                    if (it.operation.isRunning()) it else it.copy(loaded = false, operation = SessionOperation.Failed(localized("목록 조회 실패: ${e.message}", "Could not load recordings · ${e.message}")))
                }
            }
        }

    actual fun deleteSession(id: String) {
        if (id == live.value.workoutRawSession || !beginSessionOperation(SessionOperation.Deleting(id))) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                sessionMutex.withLock {
                    val wasWorkout = sessionStore.list().any { it.id == id && it.workoutRaw }
                    sessionStore.delete(id)
                    if (wasWorkout) {
                        pipeline.reloadWorkoutSpeedModel()
                        mutableWorkoutTrainingMessage.value = null
                    }
                    val items = sessionStore.list()
                    mutableSessions.update { it.copy(items = items, operation = SessionOperation.Idle) }
                }
            } catch (e: CancellationException) {
                clearRunningSessionOperation()
                throw e
            } catch (e: Exception) {
                mutableSessions.update { it.copy(operation = SessionOperation.Failed(localized("삭제 실패: ${e.message}", "Could not delete recording · ${e.message}"))) }
            }
        }
    }

    actual fun renameSession(
        id: String,
        name: String,
    ) {
        if (!beginSessionOperation(SessionOperation.Renaming(id))) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                sessionMutex.withLock {
                    sessionStore.rename(id, name)
                    val items = sessionStore.list()
                    mutableSessions.update {
                        it.copy(items = items, operation = SessionOperation.Completed(localized("기록 이름을 변경했습니다.", "Recording renamed.")))
                    }
                }
            } catch (e: CancellationException) {
                clearRunningSessionOperation()
                throw e
            } catch (e: Exception) {
                mutableSessions.update { it.copy(operation = SessionOperation.Failed(localized("이름 변경 실패: ${e.message}", "Could not rename recording · ${e.message}"))) }
            }
        }
    }

    fun saveFit(
        id: String,
        openDestination: () -> OutputStream?,
    ) {
        if (id == live.value.workoutRawSession || !beginSessionOperation(SessionOperation.Exporting(id))) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                sessionMutex.withLock {
                    require(id != live.value.workoutRawSession) { localized("기록을 종료한 뒤 내보내세요.", "Finish recording before exporting.") }
                    val file = sessionStore.exportFit(id)
                    requireNotNull(openDestination()) { localized("저장할 파일을 열지 못했습니다.", "Could not open the destination file.") }.use { destination ->
                        file.inputStream().use { it.copyTo(destination) }
                    }
                    mutableSessions.update {
                        it.copy(
                            operation = SessionOperation.Completed(localized("FIT 파일을 저장했습니다. Intervals.icu에서 가져올 수 있습니다.", "FIT file saved. You can import it into Intervals.icu.")),
                        )
                    }
                }
            } catch (e: CancellationException) {
                clearRunningSessionOperation()
                throw e
            } catch (e: Exception) {
                mutableSessions.update { it.copy(operation = SessionOperation.Failed(localized("FIT 저장 실패: ${e.message}", "Could not save FIT · ${e.message}"))) }
            }
        }
    }

    private fun beginSessionOperation(operation: SessionOperation): Boolean {
        while (true) {
            val current = mutableSessions.value
            if (current.operation.isRunning()) return false
            if (mutableSessions.compareAndSet(current, current.copy(operation = operation))) return true
        }
    }

    private fun clearRunningSessionOperation() {
        mutableSessions.update {
            if (it.operation.isRunning()) it.copy(operation = SessionOperation.Idle) else it
        }
    }

    private fun SessionOperation.isRunning() =
        this is SessionOperation.Replaying || this is SessionOperation.Deleting || this is SessionOperation.Renaming ||
            this is SessionOperation.Exporting || this is SessionOperation.Uploading || this is SessionOperation.Retraining
}
