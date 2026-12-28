package com.openrunpod

import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.openrunpod.ble.HeartRateClient
import com.openrunpod.ble.HeartRateState
import com.openrunpod.ble.PodBleClient
import com.openrunpod.ble.PodConnection
import com.openrunpod.data.IntervalsOAuthSessionStorage
import com.openrunpod.data.IntervalsRepository
import com.openrunpod.data.ModelStore
import com.openrunpod.data.Prefs
import com.openrunpod.data.SessionStore
import com.openrunpod.intervals.IntervalsRunStore
import com.openrunpod.intervals.IntervalsTrainingController
import com.openrunpod.pipeline.GaitModel
import com.openrunpod.pipeline.SpeedPipeline
import com.openrunpod.pipeline.MlModelRepository
import com.openrunpod.pipeline.MlTrainingCoordinator
import com.openrunpod.service.PodSessionService
import com.openrunpod.service.SessionCommand
import com.openrunpod.service.SessionLauncher
import com.openrunpod.ui.MainViewModel
import com.openrunpod.usb.PodUsbClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

class OpenRunPodApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
    }
}

/** Keep the singleton on Application so BLE and recording survive configuration changes. */
class AppGraph(
    app: Application,
) {
    val prefs = Prefs(app)

    // App-specific external storage allows CSV retrieval through Device Explorer or adb pull.
    private val dataRoot: File = app.getExternalFilesDir(null) ?: app.filesDir
    val sessions = SessionStore(File(dataRoot, "sessions"), prefs::workoutTrainingSelection)
    val intervals =
        IntervalsRepository(sessions, IntervalsOAuthSessionStorage(app.getSharedPreferences("intervals_oauth", Context.MODE_PRIVATE)))
    private val tone = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 90) }.getOrNull()
    internal val mlModels = MlModelRepository(app)
    val pipeline = SpeedPipeline(
        sessions,
        prefs,
        loadMambaE23 = mlModels::loadActive,
        loadGait = {
            GaitModel.load(
                app.assets.open("gait.onnx").use { it.readBytes() },
                app.assets.open("gait-check.bin").use { it.readBytes() },
            )
        },
    ) {
        tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 300)
    }
    private val mlTraining = MlTrainingCoordinator(app, mlModels)

    init {
        ModelStore(File(dataRoot, "model.json")).delete()
    }

    val heartRate = HeartRateClient(app) { pipeline.submitHeartRate(it) }
    internal val connection = PodConnection(
        PodBleClient(app, onPacket = pipeline::submit, onLinkReset = { pipeline.onConnectionReset() }),
        PodUsbClient(app, onPacket = pipeline::submit, onLinkReset = { pipeline.onConnectionReset() }),
    )

    internal val intervalsTraining = IntervalsTrainingController(
        CoroutineScope(Dispatchers.Main.immediate + SupervisorJob()),
        intervals,
        IntervalsRunStore(File(dataRoot, "intervals_runs")),
        live = { pipeline.state.value },
        motion = { pipeline.imuTraining.value.detectedMotion },
        startWorkoutRaw = pipeline::startWorkoutRaw,
        freezeWorkoutRaw = pipeline::freezeWorkoutRaw,
        updateWorkoutTarget = pipeline::updateWorkoutTarget,
        updateWorkoutGrade = pipeline::updateWorkoutGrade,
        finishWorkoutRaw = pipeline::finishWorkoutRaw,
        startStairElevation = pipeline::startStairElevation,
        stairElevation = pipeline::stairElevation,
        stairMeasurement = pipeline::stairMeasurement,
        stopStairElevation = pipeline::stopStairElevation,
        heart = { (heartRate.state.value as? HeartRateState.Connected)?.reading },
        loadLocalSpeed = { prefs.lastLocalIntervalSpeed },
        saveLocalDefaults = prefs::saveLocalIntervalDefaults,
        cue = { finished ->
            if (finished) tone?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1_000)
            else tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 300)
        },
    )

    val mainViewModelFactory =
        viewModelFactory {
            initializer {
                MainViewModel(
                    settingsRepository = prefs,
                    pipeline = pipeline,
                    mlTraining = mlTraining,
                    connection = connection,
                    heartRateClient = heartRate,
                    sessionStore = sessions,
                    intervals = intervals,
                    intervalsTraining = intervalsTraining,
                    sessionLauncher =
                        SessionLauncher { command ->
                            val action =
                                when (command) {
                                    SessionCommand.Connect -> PodSessionService.CONNECT
                                    SessionCommand.ConnectUsb -> PodSessionService.CONNECT_USB
                                    is SessionCommand.ConnectHeartRate -> PodSessionService.HEART_RATE_CONNECT
                                }
                            PodSessionService.start(
                                app, action, (command as? SessionCommand.ConnectHeartRate)?.address, connection.hasUsbPermission(),
                            )
                        },
                )
            }
        }
}
