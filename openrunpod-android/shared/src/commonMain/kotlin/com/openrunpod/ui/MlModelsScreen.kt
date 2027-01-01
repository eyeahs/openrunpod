package com.openrunpod.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.platform.formatUs
import com.openrunpod.pipeline.MlReadingStatus
import kotlinx.coroutines.CancellationException

@Composable
internal fun MlModelsScreen(vm: MainViewModel) {
    val info by vm.mlModelInfo.collectAsStateWithLifecycle()
    val training by vm.mlTrainingStatus.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val learning by vm.imuTraining.collectAsStateWithLifecycle()
    val program by vm.programRunning.collectAsStateWithLifecycle()
    val modelStatus by vm.cutoffStatus.collectAsStateWithLifecycle()
    val sessions by vm.sessions.collectAsStateWithLifecycle()
    var showDescription by rememberSaveable { mutableStateOf(false) }
    var pendingMode by rememberSaveable { mutableStateOf<MlTrainingMode?>(null) }
    var refresh by remember { mutableStateOf(0) }
    val idle = !training.busy && info != null && !program && !learning.busy && live.workoutRawSession == null
    var coverage by remember(idle, sessions.items, refresh) { mutableStateOf<MlCoverage?>(null) }
    var scanFailed by remember(idle, sessions.items, refresh) { mutableStateOf(false) }
    LaunchedEffect(idle, sessions.items, refresh) {
        if (idle) {
            try {
                coverage = vm.inspectMlTraining()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                scanFailed = true
            }
        }
    }

    fun enabled(mode: MlTrainingMode) = idle && coverage?.let { it.issue(mode) == null } == true

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(localized("현재 모델", "Current model"), style = MaterialTheme.typography.titleMedium)
                Text("P121", style = MaterialTheme.typography.titleLarge)
                Text(localized("속도", "Speed") + " · " + modelSize(info?.speedBytes))
                Text("E23-B4", style = MaterialTheme.typography.titleLarge)
                Text(localized("경사", "Grade") + " · " + modelSize(info?.gradeBytes))
                info?.let {
                    Text(localized("${it.source.title} · 학습창 ${it.trainingWindows}개",
                        "${it.source.title} · ${it.trainingWindows} training windows"), style = MaterialTheme.typography.bodySmall)
                }
                if (live.mlStatus == MlReadingStatus.Unavailable) {
                    Text(localized("P121 · E23-B4 모델 로드 실패", "Could not load P121 and E23-B4"),
                        color = MaterialTheme.colorScheme.error)
                } else if (modelStatus.isNotBlank()) {
                    Text(modelStatus, style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(onClick = { showDescription = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(localized("모델 구조 설명", "Model architecture"))
                }
            }
        }
        ComparisonCard(info)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(localized("ML 재학습", "ML retraining"), style = MaterialTheme.typography.titleMedium)
                Text(localized("트레드밀 러닝·걷기 학습과 완료한 인터벌 기록을 사용합니다.",
                    "Uses treadmill running and walking training records and completed interval activities."))
                Text(localized("휴대폰에서 학습합니다. 화면을 꺼도 진행되며 알림에서 취소할 수 있습니다.",
                    "Training continues on your phone with the screen off. You can cancel from the notification."),
                    style = MaterialTheme.typography.bodySmall)
                if (idle) {
                    val available = coverage
                    when {
                        available != null -> CoverageDetails(available)
                        scanFailed -> Text(localized("학습 기록을 확인할 수 없습니다.", "Could not inspect training records."))
                        else -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    TextButton(onClick = { refresh++ }, enabled = available != null || scanFailed) {
                        Text(localized("기록 다시 확인", "Refresh records"))
                    }
                }
                Button(onClick = { pendingMode = MlTrainingMode.Full }, enabled = enabled(MlTrainingMode.Full),
                    modifier = Modifier.fillMaxWidth()) { Text(MlTrainingMode.Full.title) }
                OutlinedButton(onClick = { pendingMode = MlTrainingMode.Recent }, enabled = enabled(MlTrainingMode.Recent),
                    modifier = Modifier.fillMaxWidth()) { Text(MlTrainingMode.Recent.title) }
                if (training.busy) {
                    if (training.progress > 0) {
                        LinearProgressIndicator(progress = { training.progress / 100f }, modifier = Modifier.fillMaxWidth())
                    } else LinearProgressIndicator(Modifier.fillMaxWidth())
                    OutlinedButton(onClick = vm::cancelMlTraining, modifier = Modifier.fillMaxWidth()) {
                        Text(localized("학습 취소", "Cancel training"))
                    }
                }
                if (training.message.isNotBlank()) {
                    Text(training.message, color = if (training.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
    if (showDescription) {
        AlertDialog(
            onDismissRequest = { showDescription = false },
            title = { Text(localized("현재 모델 구조", "Current model architecture")) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            properties = DialogProperties(usePlatformDefaultWidth = false),
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MlModelArchitecture()
                }
            },
            confirmButton = { TextButton(onClick = { showDescription = false }) { Text(localized("닫기", "Close")) } },
        )
    }
    pendingMode?.let { mode ->
        AlertDialog(
            onDismissRequest = { pendingMode = null },
            title = { Text(mode.title) },
            text = {
                Text(if (mode == MlTrainingMode.Full) localized(
                    "승인된 전체 기록으로 속도와 경사 모델의 가중치를 처음부터 학습합니다. 휴대폰에서 추론 검증까지 마치면 새 모델을 적용합니다.",
                    "Trains speed and grade weights from scratch on all approved records. The new model is applied after on-device inference checks.",
                ) else localized(
                    "현재 모델에서 시작해 최신 기록일을 포함한 최근 4일의 승인 학습창 전체와 이전 학습창 일부를 사용합니다. 휴대폰에서 추론 검증을 마치면 새 모델을 적용합니다.",
                    "Starts from the current model and uses all approved windows from the four days ending on the last recording date, plus a sample of older windows. The new model is applied after on-device inference checks.",
                ))
            },
            confirmButton = {
                TextButton(enabled = enabled(mode), onClick = { pendingMode = null; vm.startMlTraining(mode) }) {
                    Text(localized("시작", "Start"))
                }
            },
            dismissButton = { TextButton(onClick = { pendingMode = null }) { Text(localized("취소", "Cancel")) } },
        )
    }
}

private fun modelSize(bytes: Long?) = bytes?.let { formatUs("%.2f MB", it / 1_000_000.0) }
    ?: localized("확인 중", "Checking")

@Composable
private fun ComparisonCard(info: MlModelInfo?) {
    val comparison = info?.comparison
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(localized("재학습 전후 비교", "Before and after retraining"), style = MaterialTheme.typography.titleMedium)
            when (info?.comparisonStatus) {
                MlComparisonStatus.NoWindows -> Text(localized(
                    "새 모델 적용 후 비교할 수 있는 새 학습 기록이 없습니다.",
                    "No new eligible training records since the model was applied.",
                ))
                MlComparisonStatus.Failed -> Text(localized(
                    "새 학습 기록으로 모델을 비교하지 못했습니다.",
                    "Could not compare the models on new training records.",
                ))
                MlComparisonStatus.Ready -> Unit
                else -> Text(localized(
                    "재학습 후 새로 기록된 학습 데이터에서 이전 모델과 현재 모델을 비교합니다.",
                    "After retraining, new training records are used to compare the previous and current models.",
                ))
            }
            if (comparison != null) {
                if (info?.comparisonStatus != MlComparisonStatus.Ready) {
                    Text(localized("직전 비교 결과", "Last comparison"), style = MaterialTheme.typography.titleSmall)
                }
                Text(localized(
                    "새 학습 기록 ${comparison.records}개 · 공통 8초 구간 ${comparison.windows}개",
                    "${comparison.records} new training records · ${comparison.windows} matched 8-second windows",
                ))
                Text(localized("설정값 기준 평균 절대 오차 (MAE)", "Mean absolute error (MAE) against settings"),
                    style = MaterialTheme.typography.bodySmall)
                TableRow("", localized("학습 전", "Before"), localized("학습 후", "After"))
                TableRow(localized("속도 (km/h)", "Speed (km/h)"),
                    formatUs("%.3f", comparison.beforeSpeed), formatUs("%.3f", comparison.afterSpeed))
                TableRow(localized("경사 (%p)", "Grade (pp)"),
                    formatUs("%.3f", comparison.beforeGrade), formatUs("%.3f", comparison.afterGrade))
            }
        }
    }
}

@Composable
private fun CoverageDetails(coverage: MlCoverage) {
    var showConditions by rememberSaveable { mutableStateOf(false) }
    Text(localized("승인 기록 ${coverage.records}개 · 학습창 ${coverage.windows}개",
        "${coverage.records} approved records · ${coverage.windows} training windows"))
    Text(localized("최근 4일 학습창 ${coverage.recentWindows}개 (최신 기록일 기준)",
        "${coverage.recentWindows} windows in the four days ending on the latest recording date"),
        style = MaterialTheme.typography.bodySmall)
    if (coverage.excludedRecords > 0) Text(localized("형식 오류로 ${coverage.excludedRecords}개 기록 제외",
        "${coverage.excludedRecords} records excluded due to invalid format"))
    if (coverage.conditions.isNotEmpty()) {
        TextButton(onClick = { showConditions = !showConditions }) {
            Text(if (showConditions) localized("속도·경사 조합 숨기기", "Hide speed and grade combinations")
                else localized("속도·경사 조합 ${coverage.conditions.size}개 보기",
                    "View ${coverage.conditions.size} speed and grade combinations"))
        }
        if (showConditions) {
            TableRow(localized("속도 (km/h)", "Speed (km/h)"), localized("경사 (%)", "Grade (%)"),
                localized("학습창", "Windows"))
            for (condition in coverage.conditions) TableRow(
                condition.speed.toString(), condition.grade.toString(), condition.windows.toString(),
            )
        }
    }
    if (coverage.fullIssue != null && coverage.fullIssue == coverage.recentIssue) {
        Text(coverage.fullIssue, color = MaterialTheme.colorScheme.error)
    } else {
        for (mode in MlTrainingMode.entries) {
            val issue = coverage.issue(mode)
            val status = issue ?: localized("가능", "Ready")
            Text("${mode.title} · $status", style = MaterialTheme.typography.bodySmall,
                color = if (issue == null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun TableRow(first: String, second: String, third: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(first, Modifier.weight(1.5f), style = MaterialTheme.typography.bodyMedium)
        Text(second, Modifier.weight(1f), textAlign = TextAlign.End, style = MaterialTheme.typography.bodyMedium)
        Text(third, Modifier.weight(1f), textAlign = TextAlign.End, style = MaterialTheme.typography.bodyMedium)
    }
}
