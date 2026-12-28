package com.openrunpod.ui

import com.openrunpod.intervals.workoutDisplayName
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.data.IntervalsCalendarEntry
import com.openrunpod.data.IntervalsConnectionState
import com.openrunpod.data.IntervalsRunResult
import com.openrunpod.data.IntervalsRunState
import com.openrunpod.data.IntervalsWorkoutStep
import com.openrunpod.data.STAIR_STEPPER
import com.openrunpod.platform.formatUs
import kotlin.math.roundToInt

@Composable
internal fun IntervalsScreen(
    vm: MainViewModel,
    showConnection: Boolean,
    onCloseConnection: () -> Unit,
    onOpenStairs: () -> Unit,
) {
    val account by vm.intervalsConnection.collectAsStateWithLifecycle()
    val week by vm.intervalsWeek.collectAsStateWithLifecycle()
    val run by vm.intervalsRun.collectAsStateWithLifecycle()
    val launchWorkout = rememberRunningWorkoutLauncher()
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedResultId by rememberSaveable { mutableStateOf<String?>(null) }
    val result = run.results.firstOrNull { it.id == selectedResultId }
    val planned = week.entries.firstOrNull { it.id == selectedId && it.planned && it.isRun }
    val progress = run.progress
    when {
        showConnection -> {
            ScreenBackHandler(onCloseConnection)
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onCloseConnection) { Text(localized("기록으로 돌아가기", "Back to records")) }
                IntervalsConnectionSection(vm, busy = run.busy)
            }
        }
        progress != null -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(workoutDisplayName(progress.workout.name), style = MaterialTheme.typography.titleLarge)
            Button(onClick = {
                if (progress.workout.sport == STAIR_STEPPER) onOpenStairs() else launchWorkout(progress.runId)
            }) { Text(localized("운동 화면 열기", "Open workout")) }
        }
        result != null -> IntervalsResultScreen(
            result,
            busy = run.busy,
            onUpload = { vm.uploadIntervalsRun(result.id) },
            onBack = { selectedResultId = null },
        )
        planned != null -> IntervalsPlanScreen(
            planned,
            canStart = !run.busy && !run.retrySave,
            onBack = { selectedId = null },
            onStart = {
                vm.startIntervalsRun(planned)?.let { id ->
                    selectedId = null
                    launchWorkout(id)
                }
            },
        )
        else -> IntervalsWeeklyCalendar(
            week = week,
            canRead = (account as? IntervalsConnectionState.Connected)?.canReadCalendar == true,
            saved = run.results,
            onWeek = vm::showIntervalsWeek,
            onSelectRun = { selectedId = it },
            onSelectResult = { id ->
                if (run.results.any { it.id == id && it.sport == STAIR_STEPPER }) onOpenStairs() else selectedResultId = id
            },
        ) { IntervalsHeader(vm, run, onOpenStairs) }
    }
}

@Composable
private fun IntervalsHeader(vm: MainViewModel, run: IntervalsRunState, onOpenStairs: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        IntervalsConnectionSection(vm, busy = run.busy, needsCalendar = true)
        OutlinedButton(onClick = onOpenStairs) { Text(localized("계단 활동", "Stair activity")) }
        if (run.message != null || run.busy) {
            Text(run.message ?: localized("처리 중…", "Processing…"), style = MaterialTheme.typography.bodyMedium)
            if (run.retrySave) TextButton(onClick = vm::retryIntervalsSave) { Text(localized("저장 다시 시도", "Retry save")) }
        }
    }
}

@Composable
private fun IntervalsResultScreen(
    result: IntervalsRunResult,
    busy: Boolean,
    onUpload: () -> Unit,
    onBack: () -> Unit,
) {
    ScreenBackHandler(onBack)
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            TextButton(onClick = onBack) { Text(localized("주간 운동", "Weekly workouts")) }
            Text(workoutDisplayName(result.name), style = MaterialTheme.typography.headlineSmall)
            Text("${clockText(result.elapsedMs)} · ${distanceText(result.distanceM)}")
        }
        if (!result.uploaded) {
            item {
                OutlinedButton(onClick = onUpload, enabled = !busy && result.canUpload) { Text(localized("Intervals.icu에 업로드", "Upload to Intervals.icu")) }
                if (!result.canUpload) Text(localized("운동을 시작한 계정으로 연결하세요.", "Connect with the account used to start this workout."), style = MaterialTheme.typography.bodySmall)
            }
        }
        items(result.laps.size) { index ->
            val lap = result.laps[index]
            Text("${index + 1}. ${workoutDisplayName(lap.title)}", style = MaterialTheme.typography.titleMedium)
            Text("${clockText(lap.elapsedMs)} · ${distanceText(lap.distanceM)}")
            Text(sensorMetrics(lap.averageSpeedMps, lap.averageGradePct, lap.averageCadenceRpm))
            HorizontalDivider(Modifier.padding(top = 8.dp))
        }
    }
}

@Composable
private fun IntervalsPlanScreen(
    plan: IntervalsCalendarEntry,
    canStart: Boolean,
    onBack: () -> Unit,
    onStart: () -> Unit,
) {
    ScreenBackHandler(onBack)
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        TextButton(onClick = onBack) { Text(localized("주간 운동", "Weekly workouts")) }
        Text(plan.name, style = MaterialTheme.typography.headlineSmall)
        Text(localized("${plan.date} · ${plan.steps.size}개 구간", "${plan.date} · Steps ${plan.steps.size}"), style = MaterialTheme.typography.bodyMedium)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item { IntervalsWorkoutPreviewGraph(plan) }
            if (plan.description.isNotBlank()) {
                item { Text(plan.description, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp)) }
            }
            items(plan.steps.size) { index ->
                StepRow(index, plan.steps[index])
                HorizontalDivider(Modifier.padding(top = 8.dp))
            }
        }
        Button(onClick = onStart, enabled = canStart, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            Text(localized("운동 시작", "Start workout"))
        }
    }
}

@Composable
private fun StepRow(index: Int, step: IntervalsWorkoutStep) {
    Column(Modifier.padding(vertical = 3.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("${index + 1}. ${step.title}", style = MaterialTheme.typography.titleMedium)
        Text(
            listOfNotNull(
                step.distanceM?.let(::distanceText) ?: step.durationMs?.let(::clockText) ?: localized("수동 전환", "Manual advance"),
                step.cue.ifBlank { null }, step.target.ifBlank { null },
            ).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

private fun clockText(ms: Long): String {
    val seconds = (ms / 1000).coerceAtLeast(0)
    return if (seconds >= 3600) formatUs("%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    else formatUs("%d:%02d", seconds / 60, seconds % 60)
}

internal fun distanceText(metres: Double): String =
    if (metres >= 1000) formatUs("%.2f km", metres / 1000) else formatUs("%.0f m", metres)

internal fun sensorMetrics(speed: Double?, grade: Double?, cadence: Double?): String {
    val kmh = speed?.let { formatUs("%.1f km/h", it * 3.6) } ?: "— km/h"
    val pace = speed?.takeIf { it > 0 }?.let { clockText((1000 / it).roundToInt() * 1000L) } ?: "—"
    val slope = grade?.let { formatUs("%.1f%%", it) } ?: "—%"
    val rpm = cadence?.let { formatUs("%.0f rpm", it) } ?: "— rpm"
    return "$kmh, $pace/km · $slope · $rpm"
}
