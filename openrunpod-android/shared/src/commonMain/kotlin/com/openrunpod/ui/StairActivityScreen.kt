package com.openrunpod.ui

import com.openrunpod.intervals.workoutDisplayName
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.data.IntervalsConnectionState
import com.openrunpod.data.STAIR_STEPPER
import com.openrunpod.platform.formatUs

@Composable
internal fun StairActivityScreen(vm: MainViewModel, onOpenIntervalsConnection: () -> Unit) {
    val run by vm.intervalsRun.collectAsStateWithLifecycle()
    val account by vm.intervalsConnection.collectAsStateWithLifecycle()
    val training by vm.imuTraining.collectAsStateWithLifecycle()
    val pod by vm.podConnection.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val programRunning by vm.programRunning.collectAsStateWithLifecycle()
    var heightInput by rememberSaveable { mutableStateOf(vm.lastStepmillHeightCm()) }
    var startFailed by rememberSaveable { mutableStateOf(false) }
    val stepmillHeightCm = heightInput.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in 1.0..100.0 }
    var estimateHeight by rememberSaveable { mutableStateOf(vm.lastStairEstimateHeight()) }
    val active = run.progress?.takeIf { it.workout.sport == STAIR_STEPPER }
    val launchWorkout = rememberRunningWorkoutLauncher()
    val records = run.results.filter { it.sport == STAIR_STEPPER }
    LazyColumn(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Text(localized("계단 활동", "Stair activity"), style = MaterialTheme.typography.titleLarge)
            if (active == null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = estimateHeight, onClick = { estimateHeight = true }, label = { Text(localized("실제 계단", "Stairs")) })
                    FilterChip(selected = !estimateHeight, onClick = { estimateHeight = false }, label = { Text(localized("스텝밀", "Stepmill")) })
                }
                if (!estimateHeight) {
                    OutlinedTextField(
                        value = heightInput,
                        onValueChange = { heightInput = it },
                        label = { Text(localized("계단 한 칸 높이 (cm)", "Step height (cm)")) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        isError = heightInput.isNotBlank() && stepmillHeightCm == null,
                        supportingText = if (heightInput.isNotBlank() && stepmillHeightCm == null) {
                            { Text(localized("1~100 cm 범위로 입력하세요.", "Enter 1–100 cm.")) }
                        } else null,
                    )
                }
                if (!pod.connected) Text(localized("원시 IMU 기록을 시작하려면 풋팟을 연결하세요.", "Connect the pod to record raw IMU data."))
                if (startFailed) Text(localized("진행 중인 기록과 학습을 종료한 뒤 다시 시도하세요.", "Stop recording and training, then try again."))
                Button(
                    enabled = run.progress == null && !run.busy && !run.retrySave && !training.busy &&
                        run.completion?.awaitingSaveChoice != true && !programRunning && pod.connected &&
                        live.unsupportedOdrHz == null && live.workoutRawSession == null &&
                        (estimateHeight || stepmillHeightCm != null),
                    onClick = {
                        startFailed = !vm.startStairStepper(stepmillHeightCm.takeUnless { estimateHeight })
                        if (!startFailed) vm.intervalsRun.value.progress?.let { launchWorkout(it.runId) }
                    },
                ) { Text(localized("기록 시작", "Start recording")) }
            } else {
                Button(onClick = { launchWorkout(active.runId) }) { Text(localized("진행 중인 계단 활동 열기", "Open stair activity")) }
            }
            run.message?.let { Text(it) }
            if (run.retrySave) TextButton(onClick = vm::retryIntervalsSave) { Text(localized("저장 다시 시도", "Retry save")) }
        }
        if (records.isNotEmpty()) item { Text(localized("최근 계단 활동", "Recent stair activities"), style = MaterialTheme.typography.titleMedium) }
        items(records, key = { it.id }) { record ->
            Text("${workoutDisplayName(record.name)} · ${record.date} · ${stairElapsed(record.elapsedMs)}")
            record.climbedSteps?.let { StairStepsText(it, record.descendedSteps) }
            record.stepmillHeightM?.let { Text(localized("계단 높이 ${formatUs("%.1f", it * 100)} cm", "Step height ${formatUs("%.1f", it * 100)} cm")) }
            StairElevationText(record.ascentM, record.descentM)
            if (record.uploaded) {
                Text(localized("Intervals.icu 업로드 완료", "Uploaded to Intervals.icu"))
            } else {
                val connected = account is IntervalsConnectionState.Connected
                TextButton(
                    onClick = { if (connected) vm.uploadIntervalsRun(record.id) else onOpenIntervalsConnection() },
                    enabled = run.progress == null && !run.busy && !run.retrySave && (!connected || record.canUpload),
                ) { Text(localized("Intervals.icu 업로드", "Upload to Intervals.icu")) }
                if (connected && !record.canUpload) Text(localized("운동을 시작한 계정으로 연결하세요.", "Connect with the account used to start this workout."))
            }
        }
    }
}

@Composable
internal fun StairWorkoutScreen(vm: MainViewModel, runId: String, onClose: () -> Unit) {
    val run by vm.intervalsRun.collectAsStateWithLifecycle()
    val pod by vm.podConnection.collectAsStateWithLifecycle()
    val active = run.progress?.takeIf { it.runId == runId && it.workout.sport == STAIR_STEPPER }
    val awaiting = run.completion?.let { it.id == runId && it.awaitingSaveChoice } == true
    androidx.compose.runtime.LaunchedEffect(active == null, awaiting) {
        if (active == null && !awaiting) onClose()
    }
    androidx.compose.material3.Surface(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            if (active != null) item {
                Text(workoutDisplayName(active.workout.name), style = MaterialTheme.typography.headlineMedium)
                Text(stairElapsed(active.elapsedMs), style = MaterialTheme.typography.displayMedium)
                StairStepsText(active.climbedSteps ?: 0, active.descendedSteps)
                val configuredHeight = active.stepmillHeightM
                if (configuredHeight != null) {
                    Text(localized("설정한 계단 높이 ${formatUs("%.1f", configuredHeight * 100)} cm", "Set height ${formatUs("%.1f", configuredHeight * 100)} cm"))
                } else {
                    active.latestStepHeightM?.let {
                        Text(localized("최근 계단 한 칸 높이 약 ${formatUs("%.1f", it * 100)} cm", "Recent step height ~${formatUs("%.1f", it * 100)} cm"))
                    }
                }
                if (!pod.connected) Text(localized("풋팟 연결 끊김 · IMU 수신 대기", "Pod disconnected · Waiting for IMU data"))
                StairElevationText(active.ascentM, active.descentM)
                active.heartRate?.let { Text(localized("심박 $it bpm", "Heart rate $it bpm")) }
                if (configuredHeight == null) Text(active.stairMotionTitle ?: localized("계단 동작 감지 대기", "Waiting for stair motion"))
                active.stairCadenceSpm?.let { Text(formatUs(localized("케이던스 %.0f 걸음/분", "Cadence %.0f steps/min"), it)) }
                Button(enabled = active.elapsedMs >= 1000, onClick = vm::finishIntervalsRun) { Text(localized("기록 종료", "Stop recording")) }
            }
        }
        if (awaiting) ActivitySaveDialog(vm, runId)
    }
}

@Composable
private fun StairStepsText(climbed: Int, descended: Int?) {
    val descent = descended?.takeIf { it > 0 }?.let { localized(" · 내려간 계단 약 ${it}칸", " · Down ~${it}") }.orEmpty()
    Text(localized("오른 계단 약 ${climbed}칸$descent", "Steps up ~${climbed}$descent"), style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun StairElevationText(ascentM: Double?, descentM: Double?) {
    val heights = listOfNotNull(
        ascentM?.let { localized("상승 약 ${formatUs("%.1f", it)} m", "Ascent ~${formatUs("%.1f", it)} m") },
        descentM?.let { localized("하강 약 ${formatUs("%.1f", it)} m", "Descent ~${formatUs("%.1f", it)} m") },
    )
    if (heights.isNotEmpty()) Text(heights.joinToString(" · "))
}

private fun stairElapsed(elapsedMs: Long): String {
    val seconds = elapsedMs / 1000
    return localized("${seconds / 60}분 ${seconds % 60}초", "${seconds / 60}m ${seconds % 60}s")
}
