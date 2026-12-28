package com.openrunpod.intervals.ui

import com.openrunpod.ui.localized
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun RunningWarmupPanel(
    elapsedSeconds: Int,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = localized("Warmup 중", "Warming up"),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            RunningTimerText(
                text = formatClock(elapsedSeconds),
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.weight(1f),
                fontHeightRatio = 0.40f,
                maxFontSize = 102f
            )
            Text(
                text = localized("준비가 끝나면 첫 번째 Block을 시작하세요.", "Start the first block when ready."),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}

@Composable
internal fun RunningFinishedPanel(
    totalSeconds: Int,
    isUploading: Boolean = false,
    uploadError: String? = null,
    canRetryUpload: Boolean = false,
    modifier: Modifier = Modifier,
    onClose: () -> Unit,
    onRetryUpload: () -> Unit = {},
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = localized("Running Workout 완료", "Run complete"),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            Text(
                text = localized("총 ${if (totalSeconds < 60) formatClock(totalSeconds) else formatDuration(totalSeconds)}", "Total ${if (totalSeconds < 60) formatClock(totalSeconds) else formatDuration(totalSeconds)}"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            when {
                isUploading -> Text(
                    text = localized("Intervals.icu에 기록 업로드 중...", "Uploading to Intervals.icu…"),
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
                uploadError != null -> {
                    Text(
                        text = uploadError,
                        color = MaterialTheme.colorScheme.error
                    )
                    if (canRetryUpload) {
                        OutlinedButton(
                            onClick = onRetryUpload,
                            modifier = Modifier
                                .fillMaxWidth()
                        ) {
                            Text(localized("업로드 다시 시도", "Retry upload"))
                        }
                    }
                }
            }
            Button(
                onClick = onClose,
                enabled = !isUploading,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
,
                shape = RoundedCornerShape(18.dp)
            ) {
                Text(localized("닫기", "Close"))
            }
        }
    }
}
