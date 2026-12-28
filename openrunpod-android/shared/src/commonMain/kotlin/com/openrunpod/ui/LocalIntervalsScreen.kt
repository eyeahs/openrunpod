package com.openrunpod.ui

import com.openrunpod.intervals.workoutDisplayName
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.data.STAIR_STEPPER
import com.openrunpod.data.IntervalsConnectionState
import com.openrunpod.intervals.LOCAL_TREADMILL_GRADE_RANGE
import com.openrunpod.intervals.LocalIntervals
import com.openrunpod.intervals.LocalIntervalPreset
import com.openrunpod.intervals.intervalClock
import com.openrunpod.intervals.intervalPace
import com.openrunpod.intervals.intervalTimeSeconds
import com.openrunpod.platform.formatUs

@Composable
internal fun LocalIntervalsScreen(vm: MainViewModel) {
    val run by vm.intervalsRun.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val pod by vm.podConnection.collectAsStateWithLifecycle()
    val learning by vm.imuTraining.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val openWorkout = rememberRunningWorkoutLauncher()
    val active = run.progress?.takeIf { it.workout.localInterval }
    val awaitingChoice = run.completion?.awaitingSaveChoice == true

    val factoryDefaults = remember {
        LocalIntervals(vm.lastLocalIntervalSpeed() ?: 12.0, 180, 60, 3, 60, 60, settings.measurement.displayGrade)
    }
    val initial = remember { vm.localIntervalDefaults(null) ?: factoryDefaults }
    var presetName by rememberSaveable { mutableStateOf(vm.lastLocalIntervalPreset()?.name) }
    var pace by rememberSaveable { mutableStateOf(intervalPace(initial.speedKmh)) }
    var speed by rememberSaveable { mutableStateOf(intervalSpeedText(initial.speedKmh)) }
    var editingPace by rememberSaveable { mutableStateOf(false) }
    var work by rememberSaveable { mutableStateOf(intervalClock(initial.workSeconds)) }
    var rest by rememberSaveable { mutableStateOf(intervalClock(initial.restSeconds)) }
    var repeats by rememberSaveable { mutableStateOf(initial.repeats.toString()) }
    var warmup by rememberSaveable { mutableStateOf(intervalClock(initial.warmupSeconds)) }
    var cooldown by rememberSaveable { mutableStateOf(intervalClock(initial.cooldownSeconds)) }
    var gradeText by rememberSaveable { mutableStateOf(intervalSpeedText(initial.treadmillGradePct)) }
    fun applyDefaults(saved: LocalIntervals) {
        repeats = saved.repeats.toString()
        work = intervalClock(saved.workSeconds)
        rest = intervalClock(saved.restSeconds)
        warmup = intervalClock(saved.warmupSeconds)
        cooldown = intervalClock(saved.cooldownSeconds)
        gradeText = intervalSpeedText(saved.treadmillGradePct)
        speed = intervalSpeedText(saved.speedKmh)
        pace = intervalPace(saved.speedKmh)
        editingPace = false
    }
    val completed = run.completion?.takeIf { it.workout.localInterval }
    LaunchedEffect(completed?.id) {
        if (completed != null) {
            vm.localIntervalDefaults(null)?.let(::applyDefaults)
            presetName = vm.lastLocalIntervalPreset()?.name
        }
    }
    val grade = parseIntervalGrade(gradeText)
    val targetSpeed = if (editingPace) parseIntervalPace(pace) else parseIntervalSpeed(speed)
    val plan = LocalIntervals(
        targetSpeed ?: 0.0,
        intervalTimeSeconds(work) ?: -1,
        intervalTimeSeconds(rest) ?: -1,
        repeats.toIntOrNull() ?: 0,
        intervalTimeSeconds(warmup) ?: -1,
        intervalTimeSeconds(cooldown) ?: -1,
        grade ?: Double.NaN,
    )

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (active != null) {
            Button(onClick = { openWorkout(active.runId) }) { Text(localized("운동 화면 열기", "Open workout")) }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(localized("트레드밀 ML 추정", "Treadmill ML estimate"), style = MaterialTheme.typography.titleMedium)
                    val mlSpeed = active.speedMps?.takeIf { pod.connected && it >= 0.5 }
                    Text(
                        mlSpeed?.let { formatUs("%.2f km/h · %s /km", it * 3.6, intervalPace(it * 3.6)) }
                            ?: localized("연속 IMU 8초 수집 중", "Collecting 8 s of IMU data"),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    val metrics = listOfNotNull(
                        active.gradePct?.takeIf { pod.connected }?.let { formatUs(localized("경사 %.1f%%", "Grade %.1f%%"), it) },
                        active.cadenceRpm?.takeIf { pod.connected }?.let { formatUs(localized("한 발 %.0f rpm", "One foot %.0f rpm"), it) },
                    )
                    if (metrics.isNotEmpty()) Text(metrics.joinToString(" · "))
                    live.mlSettingGradePct?.takeIf { pod.connected && live.mlTemporalSeconds == 8 }?.let {
                        Text(formatUs(localized("설정 경사 추정 %.2f%%", "Estimated grade setting %.2f%%"), it))
                    }
                    if (!pod.connected) Text(localized("풋팟 재연결 대기 중", "Waiting for pod to reconnect"))
                }
            }
            var appliedText by rememberSaveable(active.runId) {
                mutableStateOf(intervalSpeedText(active.treadmillSettingGradePct ?: 0.0))
            }
            val edited = parseIntervalGrade(appliedText)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IntervalInput(localized("트레드밀 설정 경사 (%)", "Grade setting (%)"), appliedText, Modifier.weight(1f), KeyboardType.Decimal) {
                    appliedText = it
                }
                OutlinedButton(
                    enabled = edited != null && edited != active.treadmillSettingGradePct,
                    onClick = {
                        edited?.let {
                            vm.setLocalIntervalGrade(active.runId, it)
                            gradeText = intervalSpeedText(it)
                        }
                    },
                ) { Text(localized("적용", "Apply")) }
            }
            active.treadmillSettingGradePct?.let { Text(localized("적용 경사 ${intervalSpeedText(it)}%", "Applied grade ${intervalSpeedText(it)}%")) }
            val step = active.workout.steps.getOrNull(active.stepIndex)
            step?.let {
                val remainingMs = ((it.durationMs ?: 0) - active.stepElapsedMs).coerceAtLeast(0)
                Text(it.title, style = MaterialTheme.typography.titleLarge)
                if (it.target.isNotBlank()) Text(localized("목표 ${it.target}", "Target ${it.target}"))
                Text(localized("남은 시간 ${intervalClock(((remainingMs + 999) / 1000).toInt())}", "Remaining ${intervalClock(((remainingMs + 999) / 1000).toInt())}"))
            }
            Text(localized("전체 경과 ${intervalClock((active.elapsedMs / 1000).toInt())}", "Elapsed ${intervalClock((active.elapsedMs / 1000).toInt())}"))
            Button(onClick = vm::finishIntervalsRun, enabled = active.elapsedMs >= 1_000) {
                Text(localized("종료", "Finish"))
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (preset in LocalIntervalPreset.entries) {
                    FilterChip(
                        selected = presetName == preset.name,
                        onClick = {
                            val saved = vm.localIntervalDefaults(preset) ?: factoryDefaults.copy(
                                repeats = preset.repeats, workSeconds = preset.minutes * 60,
                            )
                            presetName = preset.name
                            applyDefaults(saved)
                        },
                        label = { Text(preset.key) },
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IntervalInput(localized("목표 페이스 (분:초/km)", "Pace (min:s/km)"), pace, Modifier.weight(1f)) { value ->
                    editingPace = true
                    pace = value
                    speed = parseIntervalPace(value)?.let(::intervalSpeedText).orEmpty()
                }
                IntervalInput(localized("목표 시속 (km/h)", "Speed (km/h)"), speed, Modifier.weight(1f), KeyboardType.Decimal) { value ->
                    editingPace = false
                    speed = value
                    pace = parseIntervalSpeed(value)?.let(::intervalPace).orEmpty()
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IntervalInput(localized("수행 시간 (분:초)", "Work (min:s)"), work, Modifier.weight(1f)) { work = it }
                IntervalInput(localized("휴식 시간 (분:초)", "Rest (min:s)"), rest, Modifier.weight(1f)) { rest = it }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IntervalInput(localized("웜업 (분:초)", "Warm-up (min:s)"), warmup, Modifier.weight(1f)) { warmup = it }
                IntervalInput(localized("쿨다운 (분:초)", "Cool-down (min:s)"), cooldown, Modifier.weight(1f)) { cooldown = it }
            }
            IntervalInput(localized("트레드밀 설정 경사 (%)", "Grade setting (%)"), gradeText, Modifier.fillMaxWidth(), KeyboardType.Decimal) { gradeText = it }
            IntervalInput(localized("수행 횟수", "Repeats"), repeats, Modifier.fillMaxWidth(), KeyboardType.Number) { repeats = it }
            if (!plan.valid) Text(localized("목표 속도, 블록 시간, 횟수와 설정 경사를 확인하세요.", "Check target speed, block times, repeats and grade."), color = MaterialTheme.colorScheme.error)
            if (!pod.connected) Text(localized("인터벌을 시작하려면 풋팟을 연결하세요.", "Connect the pod to start intervals."))
            Button(
                onClick = { vm.startLocalIntervals(plan, LocalIntervalPreset.entries.firstOrNull { it.name == presetName })?.let(openWorkout) },
                enabled = plan.valid && pod.connected && run.progress == null && !run.busy && !run.retrySave &&
                    !awaitingChoice && !learning.busy && live.workoutRawSession == null,
            ) { Text(localized("인터벌 시작", "Start intervals")) }
        }
        if (run.completion?.workout?.localInterval == true) {
            run.message?.let { Text(it) }
            if (run.retrySave) TextButton(onClick = vm::retryIntervalsSave) { Text(localized("저장 다시 시도", "Retry save")) }
        }
    }
}

@Composable
private fun IntervalInput(
    label: String,
    value: String,
    modifier: Modifier,
    keyboardType: KeyboardType = KeyboardType.Text,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = modifier,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
    )
}

private fun parseIntervalGrade(input: String): Double? =
    input.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in LOCAL_TREADMILL_GRADE_RANGE }

private fun parseIntervalSpeed(input: String): Double? =
    input.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in 1.0..32.4 }

private fun parseIntervalPace(input: String): Double? =
    input.takeIf { ':' in it }?.let(::intervalTimeSeconds)?.takeIf { it > 0 }
        ?.let { 3600.0 / it }?.takeIf { it in 1.0..32.4 }

private fun intervalSpeedText(speed: Double): String = formatUs("%.6f", speed).trimEnd('0').trimEnd('.')

@Composable
internal fun ActivitySaveDialog(vm: MainViewModel, runId: String? = null) {
    val run by vm.intervalsRun.collectAsStateWithLifecycle()
    val completion = run.completion?.takeIf { it.awaitingSaveChoice && (runId == null || it.id == runId) } ?: return
    val stairs = completion.workout.sport == STAIR_STEPPER
    val connection by vm.intervalsConnection.collectAsStateWithLifecycle()
    val athleteId = (connection as? IntervalsConnectionState.Connected)?.athleteId
    var upload by rememberSaveable(completion.id, athleteId) { mutableStateOf(!stairs) }
    AlertDialog(
        onDismissRequest = {},
        title = { Text(if (stairs) localized("${workoutDisplayName(completion.workout.name)} 종료", "Finish ${workoutDisplayName(completion.workout.name)}") else localized("인터벌 종료", "Finish intervals")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (stairs) localized("계단 활동과 원시 IMU 기록을 저장할까요?", "Save stair activity and raw IMU data?") else localized("이번 인터벌의 원시 IMU 기록을 저장할까요?", "Save raw IMU data for these intervals?"))
                if (athleteId != null || stairs) {
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .toggleable(value = upload, enabled = athleteId != null, role = Role.Checkbox, onValueChange = { upload = it })
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = upload, enabled = athleteId != null, onCheckedChange = null)
                        Text(localized("Intervals.icu 업로드", "Upload to Intervals.icu"))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.resolveActivitySave(save = true, uploadAthleteId = athleteId.takeIf { upload }) }) {
                Text(localized("저장", "Save"))
            }
        },
        dismissButton = {
            TextButton(onClick = { vm.resolveActivitySave(save = false, uploadAthleteId = null) }) { Text(localized("삭제", "Delete")) }
        },
    )
}
