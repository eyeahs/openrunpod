package com.openrunpod.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.data.SessionSummary
import java.io.IOException

@Composable
internal actual fun WorkoutRawActions(vm: MainViewModel, session: SessionSummary, disabled: Boolean) {
    val live by vm.live.collectAsStateWithLifecycle()
    val training by vm.workoutTrainingBusy.collectAsStateWithLifecycle()
    val activeId by vm.workoutTrainingId.collectAsStateWithLifecycle()
    val message by vm.workoutTrainingMessage.collectAsStateWithLifecycle()
    var preview by rememberSaveable { mutableStateOf(false) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    var gradeText by rememberSaveable(session.id) { mutableStateOf("") }
    var angleText by rememberSaveable(session.id) { mutableStateOf("") }
    Text(localized("러닝 워크아웃 · 원시 IMU 기록", "Running workout · Raw IMU data"))
    if (session.hasRaw && live.workoutRawSession != session.id) {
        TextButton(onClick = { preview = true }, enabled = !disabled) { Text(localized("원시 IMU 보기", "View raw IMU")) }
    } else if (session.workoutRawFinished) {
        Text(localized("수신한 풋팟 샘플이 없습니다.", "No foot pod samples received."))
    }
    if (preview) WorkoutRawPreview(vm, session.id) { preview = false }
    if (!session.workoutRawFinished || !session.hasRaw) return
    val enabled = !session.workoutTrainingLocked && !disabled && !training && live.workoutRawSession == null
    if (session.workoutTargets) {
        TextButton(onClick = { confirm = true }, enabled = enabled) {
            Text(if (session.workoutTrainingLocked && session.workoutTargetsApproved) localized("트레드밀 학습에 추가됨", "Added to treadmill training") else localized("트레드밀 목표 속도로 학습", "Train with target speeds"))
        }
    }
    if (session.workoutTrainingLocked) Text(localized("학습에 추가됨 · ML 재학습 후 다시 선택할 수 있습니다.", "Added to training. You can select it again after retraining."))
    if (activeId == session.id) {
        if (training) Text(localized("학습 중…", "Training…")) else message?.let { Text(it) }
    }
    if (confirm) {
        val grade = gradeText.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in -30.0..30.0 }
        val angle = angleText.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in -30.0..30.0 }
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(localized("트레드밀 목표 속도로 학습", "Train with target speeds")) },
            text = {
                Column {
                    Text(localized("실제 벨트 속도를 블록 목표에 맞춘 기록만 사용하세요. 속도와 경사가 안정된 8초 러닝 구간을 골라 ML 학습 기록에 추가한 뒤 재학습합니다.", "Use only workouts where belt speed matched each block target. The app adds stable 8-second running segments to the training data and retrains the model."))
                    if (session.workoutSettingGrade == null) OutlinedTextField(
                        gradeText, { gradeText = it }, label = { Text(localized("운동 내내 유지한 설정 경사 (%)", "Constant grade setting (%)")) }, singleLine = true,
                    )
                    if (session.workoutDeckAngle == null) OutlinedTextField(
                        angleText, { angleText = it }, label = { Text(localized("0%에서 측정한 기본 벨트 각도 (°)", "Belt angle at 0% (°)")) }, singleLine = true,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    vm.useWorkoutTargets(session.id, grade, angle)
                }, enabled = enabled && (session.workoutSettingGrade != null || grade != null) &&
                    (session.workoutDeckAngle != null || angle != null)) { Text(localized("속도가 일치했어요", "Speeds matched")) }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(localized("취소", "Cancel")) } },
        )
    }
}

@Composable
private fun WorkoutRawPreview(vm: MainViewModel, id: String, close: () -> Unit) {
    var text by rememberSaveable(id) { mutableStateOf(localized("불러오는 중…", "Loading…")) }
    LaunchedEffect(id) {
        text = try {
            vm.previewWorkoutRaw(id).joinToString("\n")
        } catch (_: IOException) {
            localized("원시 IMU 기록을 읽을 수 없습니다.", "Unable to read raw IMU data.")
        } catch (_: IllegalArgumentException) {
            localized("워크아웃 기록을 찾을 수 없습니다.", "Workout not found.")
        }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(localized("원시 IMU 미리보기 · 처음 24개 샘플", "Raw IMU · First 24 samples")) },
        text = {
            Text(
                text,
                modifier = Modifier.verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()),
                fontFamily = FontFamily.Monospace,
            )
        },
        confirmButton = { TextButton(onClick = close) { Text(localized("닫기", "Close")) } },
    )
}
