package com.openrunpod.ui

import com.openrunpod.ble.HeartRateScanState
import com.openrunpod.ble.HeartRateState
import com.openrunpod.ble.PodConnectionStatus
import com.openrunpod.data.IntervalsCalendarEntry
import com.openrunpod.data.IntervalsConnectionState
import com.openrunpod.data.IntervalsRunState
import com.openrunpod.data.IntervalsWeek
import com.openrunpod.data.Settings
import com.openrunpod.data.TrainingFoot
import com.openrunpod.intervals.LocalIntervals
import com.openrunpod.intervals.LocalIntervalPreset
import com.openrunpod.pipeline.TreadmillCapture
import com.openrunpod.pipeline.TreadmillFinishStep
import com.openrunpod.pipeline.TreadmillGait
import com.openrunpod.pipeline.RunningProgramOptions
import com.openrunpod.pipeline.TreadmillProgramStep
import com.openrunpod.pipeline.TreadmillProgramProgress
import com.openrunpod.pipeline.ImuTrainingState
import com.openrunpod.pipeline.LiveState
import com.openrunpod.pipeline.TrainingSpeedReplay
import com.openrunpod.pipeline.ActivityRecordResult
import com.openrunpod.pipeline.SpeedReplayPoint
import com.openrunpod.protocol.RawImuSample
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow

expect class MainViewModel {
    val intervalsConnection: StateFlow<IntervalsConnectionState>
    internal val intervalsWeek: StateFlow<IntervalsWeek>
    internal val intervalsRun: StateFlow<IntervalsRunState>
    internal fun showIntervalsWeek(offset: Int?)
    internal fun startStairStepper(stepmillHeightCm: Double?): Boolean
    internal fun lastRunningProgramOptions(): RunningProgramOptions
    internal fun lastStepmillHeightCm(): String
    internal fun startLocalIntervals(plan: LocalIntervals, preset: LocalIntervalPreset?): String?
    internal fun setLocalIntervalGrade(runId: String, gradePct: Double)
    internal fun resolveActivitySave(save: Boolean, uploadAthleteId: String?)
    internal fun lastLocalIntervalSpeed(): Double?
    internal fun lastLocalIntervalPreset(): LocalIntervalPreset?
    internal fun localIntervalDefaults(preset: LocalIntervalPreset?): LocalIntervals?
    internal fun lastStairEstimateHeight(): Boolean
    internal fun startIntervalsRun(workout: IntervalsCalendarEntry): String?
    internal fun previousIntervalsStep()
    internal fun nextIntervalsStep()
    internal fun finishIntervalsRun()
    internal fun discardIntervalsRun()
    internal fun retryIntervalsSave()
    internal fun uploadIntervalsRun(id: String)
    val settings: StateFlow<Settings>
    val live: StateFlow<LiveState>
    val heartRate: StateFlow<HeartRateState>
    val heartRateScan: StateFlow<HeartRateScanState>
    val sessions: StateFlow<SessionsState>
    internal val podConnection: StateFlow<PodConnectionStatus>
    internal val imuTraining: StateFlow<ImuTrainingState>
    internal val cutoffStatus: StateFlow<String>
    internal val mlModelInfo: StateFlow<MlModelInfo?>
    internal val mlTrainingStatus: StateFlow<MlTrainingStatus>
    internal suspend fun inspectMlTraining(): MlCoverage
    internal fun startMlTraining(mode: MlTrainingMode)
    internal fun cancelMlTraining()
    internal val programRunning: StateFlow<Boolean>
    internal val programProgress: StateFlow<TreadmillProgramProgress?>
    internal val programUpload: StateFlow<String?>
    internal fun dismissProgramUpload(id: String)
    internal val programStopPrompt: StateFlow<Boolean>
    internal val rawImuSamples: StateFlow<List<RawImuSample>>

    internal fun startTreadmillProgram(
        steps: List<TreadmillProgramStep>, foot: TrainingFoot, purpose: TreadmillCapture, completedCount: Int = 0,
        finishSteps: List<TreadmillFinishStep> = emptyList(), gradeCaptureId: String? = null,
        gradePlanKey: String? = null, referenceSpeed: Double? = null,
        runningOptions: RunningProgramOptions? = null,
    ): Job
    internal fun setTreadmillProgramGait(gait: TreadmillGait)
    internal fun requestTreadmillProgramStop(): Job
    internal fun resolveTreadmillProgramStop(save: Boolean?): Job

    val intervalsSupportsOAuth: Boolean
    fun connectIntervalsWithApiKey(athleteId: String, apiKey: String)
    fun intervalsAuthorizationUrl(): String?
    fun intervalsLoginFailedToOpen()
    fun disconnectIntervals()
    fun uploadSession(id: String)

    fun connect()
    internal fun connectUsb()
    fun disconnect()
    fun searchHeartRateDevices()
    fun stopHeartRateScan()
    fun connectHeartRate(address: String): Boolean
    fun disconnectHeartRate()
    fun adjustGrade(deltaPct: Double)
    fun setDeckAngleDegrees(v: Double)
    fun replaySession(id: String)
    internal suspend fun replayTrainingSpeeds(id: String): TrainingSpeedReplay
    internal suspend fun loadActivityRecord(id: String): ActivityRecordResult
    internal fun replayActivitySpeeds(id: String): Flow<SpeedReplayPoint>
    internal suspend fun setActivityBlockExcluded(id: String, startMs: Long, excluded: Boolean): Set<Long>
    internal fun retrainTrainingRecords(fullTemporal: Boolean, fromScratch: Boolean = false)
    internal fun restoreBaseTrainingModel()
    fun refreshSessions(): Job
    fun deleteSession(id: String)
    fun renameSession(id: String, name: String)
}
