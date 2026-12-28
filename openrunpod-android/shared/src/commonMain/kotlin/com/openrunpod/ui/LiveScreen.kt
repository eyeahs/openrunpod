package com.openrunpod.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.platform.formatUs

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LiveScreen(vm: MainViewModel) {
    val live by vm.live.collectAsStateWithLifecycle()
    val training by vm.imuTraining.collectAsStateWithLifecycle()
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val temporalSpeed = live.mlMps.takeIf { live.mlTemporalSeconds == 8 }
        val speed = temporalSpeed

        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
        ) {
            Column(
                Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("ML 속도", style = MaterialTheme.typography.titleMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        speed?.let { formatUs("%.2f", it * 3.6) } ?: "—",
                        style = MaterialTheme.typography.displayMedium,
                        fontWeight = FontWeight.Bold,
                        color = HeroAccent,
                        modifier = Modifier.alignByBaseline(),
                    )
                    Text("km/h", style = MaterialTheme.typography.titleMedium, modifier = Modifier.alignByBaseline())
                }
                Text(
                    "페이스 ${speed?.let(::pace)?.ifEmpty { "—" } ?: "—"}",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    "설정 경사 추정 · ${live.mlSettingGradePct.takeIf { live.mlTemporalSeconds == 8 }?.let { formatUs("%.2f%%", it) } ?: "—"}",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    "활동 분류 · ${training.detectedMotion?.title ?: "판정 대기 중"}",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    "실험 동작 · ${live.experimentalGait ?: "판정 대기 중"}",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    live.experimentalGaitSupport?.let { "학습 동작 · $it" } ?: "실험 모델 준비 중 또는 사용 불가",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (temporalSpeed == null) {
                    Text("연속 IMU 8초 수집 중", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        HorizontalDivider()
        Text("상세 측정값", style = MaterialTheme.typography.titleMedium)

        Text(
            formatUs("케이던스 %s · 걸음 %d · ODR %.2f Hz%s · 유실 %d · 오버런 %d",
                live.cadenceSpm?.let { formatUs("%.0f spm", it) } ?: "-",
                live.strides,
                live.odrHz,
                if (live.odrConverged) "" else " (추정 중)",
                live.lostPackets,
                live.overruns,
            ),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
