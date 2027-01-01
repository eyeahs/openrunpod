package com.openrunpod.ui

import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.data.TrainingFoot
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.ml.MAX_EXERCISE_SPEED_KMH
import kotlin.math.roundToInt
import com.openrunpod.pipeline.ImuTrainingState
import com.openrunpod.pipeline.RunningProgramOptions
import com.openrunpod.pipeline.maxRunningStrides
import com.openrunpod.pipeline.runningTargetRange
import com.openrunpod.pipeline.TreadmillProgramStep
import com.openrunpod.pipeline.adaptiveWarmup
import com.openrunpod.pipeline.adaptiveWarmupMinutes
import com.openrunpod.pipeline.walkingMinutes
import com.openrunpod.pipeline.warmupObservations
import com.openrunpod.pipeline.TreadmillCapture
import com.openrunpod.pipeline.TreadmillGait
import kotlinx.coroutines.delay
import com.openrunpod.platform.localArchiveDate

@Composable
internal fun ImuTrainingSection(vm: MainViewModel, walking: Boolean) {
    val state by vm.imuTraining.collectAsStateWithLifecycle()
    val pod by vm.podConnection.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val runningProgram by vm.programRunning.collectAsStateWithLifecycle()
    val canStart = pod.connected && live.unsupportedOdrHz == null && !state.busy && !runningProgram && live.workoutRawSession == null
    TreadmillProgram(vm, state, canStart, runningProgram, walking)
    if (!pod.connected) Text(localized("포드를 연결하면 학습을 시작할 수 있습니다.", "Connect the pod to start training."))
    if (state.message.isNotEmpty()) Text(state.message)
}

@Composable
private fun TrainingFootSelector(foot: TrainingFoot, enabled: Boolean, onSelect: (TrainingFoot) -> Unit) {
    Row(
        Modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(localized("장착 발", "Pod foot"))
        TrainingFoot.entries.forEach { option ->
            FilterChip(selected = foot == option, enabled = enabled, onClick = { onSelect(option) }, label = { Text(option.label) })
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun TreadmillProgram(vm: MainViewModel, state: ImuTrainingState, canStart: Boolean, running: Boolean, walking: Boolean) {
    val sessions by vm.sessions.collectAsStateWithLifecycle()
    LaunchedEffect(state.activeCase, running) { vm.refreshSessions() }
    var foot by rememberSaveable { mutableStateOf(TrainingFoot.Left) }
    val archiveDate by produceState(localArchiveDate()) {
        while (true) {
            value = localArchiveDate()
            delay(15_000)
        }
    }
    val durations = if (walking) walkingMinutes else adaptiveWarmupMinutes
    var minutes by rememberSaveable(walking) { mutableStateOf(12) }
    val previous = remember(walking) { if (walking) RunningProgramOptions() else vm.lastRunningProgramOptions() }
    var easy by rememberSaveable(walking) { mutableStateOf(previous.easy) }
    var includeFast by rememberSaveable(walking) { mutableStateOf(previous.includeStrides) }
    var strideCount by rememberSaveable(walking) { mutableStateOf(previous.strideCount) }
    val count = strideCount.coerceAtMost(maxRunningStrides(minutes))
    var targetText by rememberSaveable(walking) { mutableStateOf((previous.targetTenths / 10.0).toString()) }
    var strideSpeedText by rememberSaveable(walking) {
        mutableStateOf(previous.strideSpeedTenths?.let { (it / 10.0).toString() }.orEmpty())
    }
    val target = targetText.trim().replace(',', '.').toDoubleOrNull()
        ?.takeIf { it in runningTargetRange.first / 10.0..runningTargetRange.last / 10.0 }
        ?.let { (it * 10).roundToInt() }
    val validTarget = walking || target != null
    val customStrideSpeed = strideSpeedText.trim().replace(',', '.').toDoubleOrNull()
        ?.takeIf { it in 6.0..MAX_EXERCISE_SPEED_KMH }
        ?.let { (it * 10).roundToInt() }
    val validStrideSpeed = !includeFast || strideSpeedText.isBlank() || customStrideSpeed != null
    val observations = remember(sessions.items, walking) {
        val records = if (walking) sessions.items.filter { it.trainingGait == TreadmillGait.Walking.title } else sessions.items
        warmupObservations(records.filterNot { it.validationOnly })
    }
    val plan = remember(walking, minutes, easy, archiveDate, observations, includeFast, customStrideSpeed, target, count) {
        if (!validTarget || !validStrideSpeed) emptyList() else adaptiveWarmup(
            minutes, easy, archiveDate.toInt(), observations, customStrideSpeed.takeIf { includeFast },
            walkingOnly = walking, targetSpeedTenths = target.takeUnless { walking },
            strideCount = if (includeFast) count else 0,
        )
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (duration in durations) {
            FilterChip(selected = minutes == duration, onClick = { minutes = duration },
                enabled = !running, label = { Text(localized("${duration}분", "${duration} min")) })
        }
    }
    val openProgram = rememberTreadmillProgramLauncher()
    Button(
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        enabled = running || (sessions.loaded && canStart && !state.busy && plan.isNotEmpty()),
        onClick = {
            if (running) {
                vm.requestTreadmillProgramStop()
                openProgram()
            } else {
                vm.startTreadmillProgram(plan.map { step ->
                    TreadmillProgramStep(RawSpeedCase(step.setting.gradeTenths / 10.0, step.setting.speedTenths / 10.0),
                        durationSeconds = step.durationSeconds, walkingOnly = walking,
                        isStride = step.isStride)
                }, foot, TreadmillCapture.Training, runningOptions = if (walking) null else RunningProgramOptions(
                    targetTenths = checkNotNull(target), strideCount = count, includeStrides = includeFast,
                    strideSpeedTenths = customStrideSpeed, easy = easy,
                ))
            }
        },
    ) { Text(if (running) localized("중단", "Stop") else localized("시작", "Start")) }
    if (running) OutlinedButton(onClick = openProgram, modifier = Modifier.fillMaxWidth()) { Text(localized("운동 화면 열기", "Open workout")) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!walking) {
                OutlinedTextField(
                    value = targetText,
                    onValueChange = { targetText = it },
                    label = { Text(localized("목표 속도 (km/h)", "Target speed (km/h)")) },
                    supportingText = {
                        Text(if (validTarget) localized("본운동에서 오래 유지할 속도 · 8.0–12.0 km/h",
                            "Main running pace · 8.0–12.0 km/h") else localized("8.0–12.0 km/h를 입력하세요.", "Enter 8.0–12.0 km/h."))
                    },
                    enabled = !running,
                    isError = !validTarget,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
                ProgramOption(localized("후반 스트라이드 실행", "Add strides near the end"), includeFast, enabled = !running) { includeFast = it }
                Column(modifier = Modifier.padding(start = 24.dp)) {
                    Text(localized("스트라이드 횟수", "Stride repetitions"))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (repetitions in 1..maxRunningStrides(minutes)) {
                            FilterChip(
                                selected = count == repetitions,
                                onClick = { strideCount = repetitions },
                                enabled = includeFast && !running,
                                label = { Text(localized("${repetitions}회", "$repetitions")) },
                            )
                        }
                    }
                    ProgramOption(localized("완화 모드 · 켜면 13.6–13.9, 끄면 14.0–14.3 km/h", "Easy mode · On 13.6–13.9, off 14.0–14.3 km/h"),
                        easy, enabled = includeFast && !running && strideSpeedText.isBlank()) { easy = it }
                    OutlinedTextField(
                        value = strideSpeedText,
                        onValueChange = { strideSpeedText = it },
                        label = { Text(localized("스트라이드 속도 (km/h)", "Stride speed (km/h)")) },
                        placeholder = { Text(localized("자동", "Auto")) },
                        supportingText = {
                            Text(if (!validStrideSpeed) localized("6.0–30.0 km/h를 입력하세요.", "Enter 6.0–30.0 km/h.") else localized("비워 두면 자동 · 경사 0–1%", "Blank for auto · Grade 0–1%"))
                        },
                        enabled = includeFast && !running,
                        isError = !validStrideSpeed,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            TrainingFootSelector(foot, !state.busy && !running) { foot = it }
        }
    }
    if (!running && plan.isNotEmpty()) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(localized("다음 학습 · 저장 기록 ${observations.size}건 반영 · ${minutes}분", "Next session · Records ${observations.size} · ${minutes} min"),
                    style = MaterialTheme.typography.titleMedium)
                var strideNumber = 0
                plan.forEachIndexed { index, step ->
                    if (step.isStride) strideNumber++
                    val phase = when {
                        walking -> ""
                        step.isStride -> localized(" · 스트라이드 $strideNumber/$count", " · Stride $strideNumber/$count")
                        plan.getOrNull(index - 1)?.isStride == true -> localized(" · 회복", " · Recovery")
                        index != plan.lastIndex - 1 -> ""
                        !includeFast -> localized(" · 스트라이드 생략, 직전 속도 유지", " · Skip strides and hold speed")
                        else -> ""
                    }
                    val seconds = (step.startSeconds % 60).toString().padStart(2, '0')
                    Text(localized("${step.startSeconds / 60}:$seconds · ${step.durationSeconds}초 · ${step.setting.speedTenths / 10.0} km/h · ${step.setting.gradeTenths / 10.0}%$phase", "${step.startSeconds / 60}:$seconds · ${step.durationSeconds}s · ${step.setting.speedTenths / 10.0} km/h · ${step.setting.gradeTenths / 10.0}%$phase"))
                }
            }
        }
    }
}

@Composable
private fun ProgramOption(text: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange)
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(text)
    }
}
