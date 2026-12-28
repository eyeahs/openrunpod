package com.openrunpod.intervals.ui

import com.openrunpod.intervals.workoutDisplayName
import com.openrunpod.ui.localized
import androidx.activity.compose.BackHandler
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.ble.HeartRateState
import com.openrunpod.data.IntervalsConnectionState
import com.openrunpod.ui.HeartRateConnectionSection
import com.openrunpod.ui.LabelAdjustment
import com.openrunpod.ui.MainViewModel
import com.openrunpod.ui.distanceText
import com.openrunpod.ui.sensorMetrics
import com.openrunpod.platform.formatUs
import kotlinx.coroutines.delay

/** The IntervalsGym execution screen driven by the OpenRunPod workout and FIT recorder. */
@Composable
internal fun RunningWorkoutScreen(vm: MainViewModel, runId: String, onClose: () -> Unit) {
    val run by vm.intervalsRun.collectAsStateWithLifecycle()
    val connection by vm.intervalsConnection.collectAsStateWithLifecycle()
    val heartRate by vm.heartRate.collectAsStateWithLifecycle()
    val progress = run.progress?.takeIf { it.runId == runId }
    val completed = run.completion?.takeIf { it.id == runId }
    val workout = progress?.workout ?: completed?.workout

    LaunchedEffect(workout, completed?.uploaded, run.busy) {
        if (workout == null || (completed?.uploaded == true && !run.busy)) onClose()
    }
    if (workout == null) return

    val blocks = remember(workout) { workout.workoutGraphBlocks() }
    val targetTextOverrides = progress?.targetOverrides ?: completed?.targetOverrides.orEmpty()
    val displayBlocks = remember(blocks, targetTextOverrides) { blocks.withTargetOverrides(targetTextOverrides) }
    val phase = when {
        completed != null -> RunningSessionPhase.FINISHED
        progress?.warmupElapsedMs != null -> RunningSessionPhase.WARMUP
        else -> RunningSessionPhase.BLOCK
    }
    val index = progress?.stepIndex ?: blocks.lastIndex
    val block = displayBlocks.getOrNull(index)
    val step = workout.steps.getOrNull(index)
    val totalSeconds = blocks.lastOrNull()?.endSecond ?: 0
    val stepElapsedMs = progress?.stepElapsedMs ?: 0
    val stepDistanceM = progress?.stepDistanceM ?: 0.0
    val distance = step?.distanceM
    val duration = step?.durationMs
    val remainingSeconds = duration?.let { ((it - stepElapsedMs + 999) / 1_000).coerceAtLeast(0).toInt() } ?: 0
    val countDown = when {
        distance != null -> localized("남은 거리", "Distance left") to distanceText((distance - stepDistanceM).coerceAtLeast(0.0))
        duration != null -> localized("남은 시간", "Time left") to formatClock(remainingSeconds)
        else -> localized("경과 시간", "Elapsed time") to formatClock((stepElapsedMs / 1_000).toInt())
    }
    val graphCursor = when (phase) {
        RunningSessionPhase.WARMUP -> null
        RunningSessionPhase.FINISHED -> totalSeconds
        RunningSessionPhase.BLOCK -> block?.let {
            val fraction = when {
                distance != null -> stepDistanceM / distance
                duration != null -> stepElapsedMs.toDouble() / duration
                else -> 0.0
            }.coerceIn(0.0, 1.0)
            (it.startSecond + it.durationSeconds * fraction).toInt()
        }
    }
    val isUrgent = phase == RunningSessionPhase.BLOCK && distance == null && remainingSeconds in 1..5
    var blinkOn by remember { mutableStateOf(false) }
    LaunchedEffect(isUrgent) {
        blinkOn = false
        while (isUrgent) {
            delay(300)
            blinkOn = !blinkOn
        }
    }
    val heartRateSamples = progress?.heartRateSamples
    val samples = remember(heartRateSamples) {
        heartRateSamples.orEmpty().map { HeartRateSample(it.timestampMs, it.bpm) }
    }

    var showStop by rememberSaveable(runId) { mutableStateOf(false) }
    var showHeartRate by rememberSaveable(runId) { mutableStateOf(false) }
    var showTreadmill by rememberSaveable(runId) { mutableStateOf(false) }

    fun requestExit() {
        if (!run.busy) {
            if (completed != null) onClose() else showStop = true
        }
    }

    fun updateTarget(speedDelta: Float = 0f, inclineDelta: Float = 0f) {
        block?.let { vm.setIntervalsTarget(runId, index, it.runningTargetOverride(speedDelta, inclineDelta)) }
    }

    BackHandler { requestExit() }
    if (showStop && progress != null) {
        RunningStopSaveDialog(
            onDismiss = { showStop = false },
            onSave = {
                showStop = false
                vm.finishIntervalsRun()
            },
            onDiscard = {
                vm.discardIntervalsRun()
                onClose()
            },
            canSave = progress.elapsedMs >= 1_000,
        )
    }
    if (showHeartRate) {
        AlertDialog(
            onDismissRequest = { showHeartRate = false },
            text = { HeartRateConnectionSection(vm) },
            confirmButton = { TextButton(onClick = { showHeartRate = false }) { Text(localized("닫기", "Close")) } },
        )
    }
    if (showTreadmill) {
        val settings by vm.settings.collectAsStateWithLifecycle()
        AlertDialog(
            onDismissRequest = { showTreadmill = false },
            title = { Text(localized("트레드밀 설정 경사", "Treadmill grade setting")) },
            text = { LabelAdjustment(localized("표시 경사", "Displayed grade"), formatUs("%.1f%%", settings.measurement.displayGrade), 1.0, 0.5, vm::adjustGrade) },
            confirmButton = { TextButton(onClick = { showTreadmill = false }) { Text(localized("닫기", "Close")) } },
        )
    }

    RunningSessionScaffold(
        routineName = workoutDisplayName(workout.name),
        phase = phase,
        isUploading = run.busy,
        uploadError = completed?.error,
        measurementText = progress?.let {
            localized("풋팟 · ", "Foot pod · ") + sensorMetrics(it.speedMps, it.gradePct, it.cadenceRpm) +
                (it.n27aMps?.let { speed -> "\nN27A · " + formatKmh((speed * 3.6).toFloat()) } ?: "")
        },
        onMeasurementClick = { showTreadmill = true },
        completedSeconds = ((completed?.elapsedMs ?: 0) / 1_000).toInt(),
        countdownLabel = countDown.first,
        countdownText = countDown.second,
        displayBlocks = displayBlocks,
        totalSeconds = totalSeconds,
        progressSeconds = graphCursor,
        heartRateSamples = samples,
        isHeartRateConnected = heartRate is HeartRateState.Connected,
        heartRateBpm = progress?.heartRate,
        warmupElapsedSeconds = ((progress?.warmupElapsedMs ?: 0) / 1_000).toInt(),
        currentBlock = block,
        currentBlockIndex = index,
        blockCount = blocks.size,
        blockRemainingSeconds = remainingSeconds.takeIf { isUrgent } ?: 0,
        blinkOn = blinkOn,
        isLastBlock = index == blocks.lastIndex,
        onHeartRateClick = { showHeartRate = true },
        onBackRequested = ::requestExit,
        onStopRequested = { showStop = true },
        onFinishedClose = onClose,
        onRetryUpload = {
            if (run.retrySave) vm.retryIntervalsSave()
            else completed?.let { vm.uploadIntervalsRun(it.id) }
        },
        canRetryUpload = run.retrySave || connection is IntervalsConnectionState.Connected,
        onSpeedDecrease = { updateTarget(speedDelta = -RUNNING_SPEED_STEP_KMH) },
        onSpeedIncrease = { updateTarget(speedDelta = RUNNING_SPEED_STEP_KMH) },
        onInclineDecrease = { updateTarget(inclineDelta = -RUNNING_INCLINE_STEP_PERCENT) },
        onInclineIncrease = { updateTarget(inclineDelta = RUNNING_INCLINE_STEP_PERCENT) },
        onPreviousBlock = vm::previousIntervalsStep,
        onPrimaryAction = vm::nextIntervalsStep,
    )
}
