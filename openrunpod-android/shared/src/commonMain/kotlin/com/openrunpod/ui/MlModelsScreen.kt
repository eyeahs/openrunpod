package com.openrunpod.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.platform.formatUs

@Composable
internal fun MlModelsScreen(vm: MainViewModel) {
    val info by vm.mlModelInfo.collectAsStateWithLifecycle()
    val training by vm.mlTrainingStatus.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val learning by vm.imuTraining.collectAsStateWithLifecycle()
    val program by vm.programRunning.collectAsStateWithLifecycle()
    val modelStatus by vm.cutoffStatus.collectAsStateWithLifecycle()
    var showDescription by rememberSaveable { mutableStateOf(false) }
    var pendingMode by rememberSaveable { mutableStateOf<MlTrainingMode?>(null) }
    val enabled = !training.busy && info != null && !program && !learning.busy && live.workoutRawSession == null

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("현재 모델", style = MaterialTheme.typography.titleMedium)
                Text("P66", style = MaterialTheme.typography.titleLarge)
                Text("속도 · " + (info?.let { formatUs("%.2f MB", it.speedBytes / 1_000_000.0) } ?: "확인 중"))
                Text("E23-B4", style = MaterialTheme.typography.titleLarge)
                Text("경사 · " + (info?.let { formatUs("%.2f MB", it.gradeBytes / 1_000_000.0) } ?: "확인 중"))
                info?.let { Text("${it.source} · 학습창 ${it.trainingWindows}개", style = MaterialTheme.typography.bodySmall) }
                if (modelStatus.isNotBlank()) Text(modelStatus, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { showDescription = true }, modifier = Modifier.fillMaxWidth()) { Text("모델 구조 설명") }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("ML 재학습", style = MaterialTheme.typography.titleMedium)
                Text("트레드밀 런닝·걷기 학습과 완료된 활동 인터벌 기록을 사용합니다.")
                Text("휴대폰에서 학습합니다. 화면을 꺼도 진행되며 알림에서 취소할 수 있습니다.", style = MaterialTheme.typography.bodySmall)
                Button(onClick = { pendingMode = MlTrainingMode.Full }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                    Text(MlTrainingMode.Full.title)
                }
                OutlinedButton(onClick = { pendingMode = MlTrainingMode.Recent }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                    Text(MlTrainingMode.Recent.title)
                }
                if (training.busy) {
                    if (training.progress > 0) {
                        LinearProgressIndicator(progress = { training.progress / 100f }, modifier = Modifier.fillMaxWidth())
                    } else LinearProgressIndicator(Modifier.fillMaxWidth())
                    OutlinedButton(onClick = vm::cancelMlTraining, modifier = Modifier.fillMaxWidth()) {
                        Text("학습 취소")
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
            title = { Text("현재 모델 구조") },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            properties = DialogProperties(usePlatformDefaultWidth = false),
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MlModelArchitecture()
                }
            },
            confirmButton = { TextButton(onClick = { showDescription = false }) { Text("닫기") } },
        )
    }
    pendingMode?.let { mode ->
        AlertDialog(
            onDismissRequest = { pendingMode = null },
            title = { Text(mode.title) },
            text = {
                Text(if (mode == MlTrainingMode.Full)
                    "승인된 전체 기록으로 속도와 경사 모델의 가중치를 처음부터 학습합니다. 휴대폰에서 추론 검증까지 마치면 새 모델을 적용합니다."
                else "현재 모델의 가중치에서 시작해 최근 기록일 기준 4일 이내 승인 기록과 이전 학습 데이터를 함께 사용합니다. 휴대폰에서 추론 검증까지 마치면 새 모델을 적용합니다.")
            },
            confirmButton = {
                TextButton(enabled = enabled, onClick = { pendingMode = null; vm.startMlTraining(mode) }) { Text("시작") }
            },
            dismissButton = { TextButton(onClick = { pendingMode = null }) { Text("취소") } },
        )
    }
}
