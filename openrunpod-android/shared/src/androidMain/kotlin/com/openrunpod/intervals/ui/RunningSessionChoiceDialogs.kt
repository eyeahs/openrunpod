package com.openrunpod.intervals.ui

import com.openrunpod.ui.localized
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
        title = { Text(localized("운동 중지", "Stop workout")) },
        text = {
            Text(
                if (canSave) localized("현재까지 수행한 러닝 기록을 저장하고 Intervals.icu에 업로드할까요?", "Save this run and upload it to Intervals.icu?")
                else localized("아직 저장할 러닝 구간이 없습니다.", "There are no running segments to save yet."),
            )
        },
        confirmButton = {
            TextButton(
                onClick = onSave,
                enabled = canSave,
            ) {
                Text(localized("저장", "Save"))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDiscard,
            ) {
                Text(localized("삭제", "Delete"))
            }
        }
    )
}
