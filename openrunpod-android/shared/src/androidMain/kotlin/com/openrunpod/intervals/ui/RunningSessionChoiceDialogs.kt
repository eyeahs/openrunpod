package com.openrunpod.intervals.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

@Composable
internal fun RunningStopSaveDialog(
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    onDiscard: () -> Unit,
    canSave: Boolean = true,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("운동 중지") },
        text = {
            Text(
                if (canSave) "현재까지 수행한 러닝 기록을 저장하고 Intervals.icu에 업로드할까요?"
                else "아직 저장할 러닝 구간이 없습니다.",
            )
        },
        confirmButton = {
            TextButton(
                onClick = onSave,
                enabled = canSave,
            ) {
                Text("저장")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDiscard,
            ) {
                Text("삭제")
            }
        }
    )
}
