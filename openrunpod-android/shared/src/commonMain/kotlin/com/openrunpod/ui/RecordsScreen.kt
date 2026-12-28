@file:Suppress("ktlint:standard:function-naming")

package com.openrunpod.ui

import com.openrunpod.pipeline.GradeCaptureRole
import com.openrunpod.platform.formatUs
import com.openrunpod.platform.formatSessionStart
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.data.IntervalsConnectionState
import com.openrunpod.data.SessionSummary

@Composable
internal fun RecordsScreen(
    vm: MainViewModel,
    isMlTraining: Boolean = false,
    onOpenIntervalsConnection: () -> Unit,
) {
    val state by vm.sessions.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val intervals by vm.intervalsConnection.collectAsStateWithLifecycle()
    val imuTraining by vm.imuTraining.collectAsStateWithLifecycle()
    val programRunning by vm.programRunning.collectAsStateWithLifecycle()
    val records = remember(state.items, isMlTraining) {
        if (isMlTraining) emptyList() else state.items.filterNot { it.isMlTraining || it.isTreadmillProgramActivity }
            .asReversed().sortedByDescending { it.startedAtMs ?: Long.MIN_VALUE }
    }
    val trainingGroups = remember(state.items, isMlTraining) {
        if (isMlTraining) treadmillTrainingGroups(state.items) else emptyList()
    }
    val operation = state.operation
    val busy =
        operation is SessionOperation.Replaying ||
            operation is SessionOperation.Deleting || operation is SessionOperation.Renaming || operation is SessionOperation.Exporting ||
            operation is SessionOperation.Uploading || operation is SessionOperation.Retraining
    val saveFit = rememberFitExportAction(vm)
    var selectedTrainingGroup by remember { mutableStateOf<String?>(null) }
    var deleteTarget by remember { mutableStateOf<SessionSummary?>(null) }
    var replayTarget by remember { mutableStateOf<SessionSummary?>(null) }

    // 기록을 종료하거나 이 탭으로 돌아오면 디스크에 저장된 최신 목록을 읽는다.
    LaunchedEffect(live.workoutRawSession, imuTraining.activeCase, programRunning) {
        vm.refreshSessions()
    }

    val recordCard: @Composable (SessionSummary) -> Unit = { session ->
        val recording = session.id == live.workoutRawSession
        var actionsOpen by remember { mutableStateOf(false) }
        val uploaded =
            (intervals as? IntervalsConnectionState.Connected)?.athleteId?.let {
                it == session.intervalsUpload?.athleteId
            } == true
        val trainingTitle = if (session.isTreadmillProgramActivity) "전체 운동 기록 · ${session.name}" else trainingListTitle(session)
        Card(
            onClick = { replayTarget = session },
            modifier = Modifier.fillMaxWidth(),
            enabled = if (isMlTraining) operation !is SessionOperation.Retraining else !busy && !recording,
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(trainingTitle ?: session.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                if (session.name != session.id) Text(session.id, style = MaterialTheme.typography.bodySmall)
                if (!isMlTraining || session.isTreadmillProgramActivity) {
                    val start = session.startedAtMs?.let(::formatSessionStart) ?: "시각 정보 없음"
                    val duration = if (recording) "기록 중"
                        else session.durationMs?.let(::sessionDuration) ?: "시간 정보 없음"
                    Text("시작 $start · 총 수행 시간 $duration", style = MaterialTheme.typography.bodySmall)
                }
                if (session.validationOnly) Text("검증 전용", style = MaterialTheme.typography.bodySmall)
                GradeCaptureRole.entries.firstOrNull { it.key == session.gradeCaptureRole }?.let {
                    Text(it.title, style = MaterialTheme.typography.bodySmall)
                }
                session.trainingGait?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                session.trainingFoot?.let { Text("장착 발 ${it.label}", style = MaterialTheme.typography.bodySmall) }
                if (recording) Text("기록 중", color = MaterialTheme.colorScheme.primary)
                if (!isMlTraining || session.strides > 0) Text("걸음 ${session.strides} · 라벨 ${session.labeled}")
                if (session.labelsKmh.isNotEmpty()) {
                    Text("속도 ${session.labelsKmh.joinToString { formatUs("%.1f", it) }} km/h")
                }
                if (trainingTitle == null && session.gradesPct.isNotEmpty()) {
                    Text("경사 ${session.gradesPct.joinToString { formatUs("%.1f", it) }}%")
                }
                if (session.replayed) Text("현재 알고리즘으로 재처리됨", style = MaterialTheme.typography.bodySmall)
                if (uploaded) {
                    Text("Intervals.icu 업로드 완료", style = MaterialTheme.typography.bodySmall)
                }
                if (session.workoutRaw) {
                    if (isMlTraining) {
                        WorkoutRawActions(vm, session, busy || recording)
                    } else {
                        Text("러닝 워크아웃 · 원시 IMU 기록")
                        if (session.workoutRawFinished && !session.hasRaw) Text("수신한 풋팟 샘플이 없습니다.")
                    }
                }
                val progress = when (operation) {
                    SessionOperation.Deleting(session.id) -> "삭제 중…"
                    SessionOperation.Renaming(session.id) -> "이름 변경 중…"
                    SessionOperation.Exporting(session.id) -> "FIT 생성 중…"
                    SessionOperation.Uploading(session.id) -> "업로드 중…"
                    SessionOperation.Replaying(session.id) -> "재처리 중…"
                    else -> null
                }
                progress?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box {
                        TextButton(onClick = { actionsOpen = true }, enabled = !busy) { Text("기록 관리") }
                        DropdownMenu(expanded = actionsOpen, onDismissRequest = { actionsOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("FIT 파일 저장") },
                                enabled = !busy && !recording,
                                onClick = {
                                    actionsOpen = false
                                    val filename = session.name.map { if (it in "/\\:*?\"<>|") '_' else it }.joinToString("")
                                    saveFit(session.id, "$filename.fit")
                                },
                            )
                            if (!isMlTraining) {
                                DropdownMenuItem(
                                    text = { Text("Intervals.icu 업로드") },
                                    enabled = !busy && !recording && !uploaded && !session.workoutRaw,
                                    onClick = {
                                        actionsOpen = false
                                        if (vm.intervalsConnection.value is IntervalsConnectionState.Connected) {
                                            vm.uploadSession(session.id)
                                        } else {
                                            onOpenIntervalsConnection()
                                        }
                                    },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("삭제") },
                                enabled = !busy && !recording,
                                onClick = {
                                    actionsOpen = false
                                    deleteTarget = session
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!isMlTraining) item {
            IntervalsConnectionSection(vm, busy = busy)
            Text("러닝 기록", style = MaterialTheme.typography.titleLarge)
        }
        when (operation) {
            is SessionOperation.Completed -> item { Text(operation.message) }
            is SessionOperation.Failed -> item { Text(operation.message, color = MaterialTheme.colorScheme.error) }
            else -> Unit
        }
        if (isMlTraining) item { Text("최근 기록", style = MaterialTheme.typography.titleMedium) }
        if (records.isEmpty() && trainingGroups.isEmpty()) {
            item {
                Text("아직 저장된 기록이 없습니다.")
            }
        }
        if (isMlTraining) {
            items(trainingGroups, key = { it.key }) { group ->
                Card(
                    onClick = { selectedTrainingGroup = group.key },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(group.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        val start = group.startedAtMs?.let(::formatSessionStart)
                        Text(
                            listOfNotNull(start, "상세 기록 ${group.sessions.size}개").joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        } else {
            items(records, key = { it.id }) { recordCard(it) }
        }
    }

    val trainingGroup = trainingGroups.firstOrNull { it.key == selectedTrainingGroup }
    val detailListState = key(selectedTrainingGroup) { rememberLazyListState() }
    var showGroupConnection by remember(selectedTrainingGroup) { mutableStateOf(false) }
    if (trainingGroup != null && replayTarget == null && deleteTarget == null) {
        AlertDialog(
            onDismissRequest = { selectedTrainingGroup = null },
            title = { Text(trainingGroup.title) },
            text = {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
                    state = detailListState,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (showGroupConnection && intervals !is IntervalsConnectionState.Connected) {
                        item { IntervalsConnectionSection(vm, busy = busy) }
                    }
                    when (operation) {
                        is SessionOperation.Completed -> item { Text(operation.message) }
                        is SessionOperation.Failed -> item { Text(operation.message, color = MaterialTheme.colorScheme.error) }
                        is SessionOperation.Uploading -> if (operation.id == trainingGroup.activity?.id) {
                            item { Text("업로드 중…") }
                        }
                        else -> Unit
                    }
                    trainingGroup.activity?.let { activity ->
                        item(key = activity.id) { recordCard(activity) }
                    }
                    items(trainingGroup.sessions, key = { it.id }) { recordCard(it) }
                }
            },
            dismissButton = { TextButton(onClick = { selectedTrainingGroup = null }) { Text("닫기") } },
            confirmButton = {
                val activity = trainingGroup.activity
                val connected = intervals as? IntervalsConnectionState.Connected
                val uploaded = connected != null && activity?.intervalsUpload?.athleteId == connected.athleteId
                TextButton(
                    enabled = activity != null && !busy && !uploaded,
                    onClick = {
                        if (activity != null) {
                            if (connected != null) vm.uploadSession(activity.id)
                            else showGroupConnection = true
                        }
                    },
                ) {
                    Text(if (uploaded) "업로드 완료" else "Intervals.icu 업로드")
                }
            },
        )
    }

    replayTarget?.let { session ->
        if (isMlTraining) TrainingReplayDialog(vm, session, onClose = { replayTarget = null })
        else ActivityRecordDialog(vm, session, onClose = { replayTarget = null })
    }
    deleteTarget?.let { session ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("기록 삭제") },
            text = { Text("‘${session.name}’ 기록과 원시 데이터를 삭제할까요? 삭제한 기록은 복구할 수 없습니다.") },
            confirmButton = {
                TextButton(onClick = {
                    vm.deleteSession(session.id)
                    deleteTarget = null
                }) { Text("삭제") }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("취소") } },
        )
    }
}

private val defaultTrainingTitle = Regex("""(6축 ML · -?\d+(?:\.\d+)?%) · (\d+(?:\.\d+)? km/h)""")

internal fun trainingListTitle(session: SessionSummary): String? {
    val actualGrade = session.trainingReferenceGradePct ?: return null
    val (configuredGrade, speed) = defaultTrainingTitle.matchEntire(session.name)?.destructured ?: return null
    return formatUs("%s (실측 %.2f%%) · %s", configuredGrade, actualGrade, speed)
}

private fun sessionDuration(durationMs: Long): String {
    val seconds = durationMs / 1_000
    val hours = seconds / 3_600
    val minutes = seconds / 60 % 60
    return if (hours > 0) "${hours}시간 ${minutes}분 ${seconds % 60}초"
        else "${minutes}분 ${seconds % 60}초"
}
