package com.openrunpod.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.algo.HeartRateHistory
import com.openrunpod.ble.HeartRateState
import com.openrunpod.pipeline.MlReadingStatus
import com.openrunpod.platform.elapsedRealtimeMs
import com.openrunpod.platform.formatUs
import kotlinx.coroutines.delay

@Composable
internal fun LiveScreen(vm: MainViewModel, onDevices: () -> Unit) {
    val pod by vm.podConnection.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val heartRate by vm.heartRate.collectAsStateWithLifecycle()
    val training by vm.imuTraining.collectAsStateWithLifecycle()
    var expanded by rememberSaveable { mutableStateOf(false) }
    val clock by produceState(elapsedRealtimeMs()) {
        while (true) {
            delay(1000)
            value = elapsedRealtimeMs()
        }
    }
    val pulse = (heartRate as? HeartRateState.Connected)?.reading
        ?.takeIf { it.sensorContact != false && clock - it.elapsedMs <= HeartRateHistory.STALE_MS }?.bpm
    val unsupported = live.unsupportedOdrHz
    val connected = pod.connected && unsupported == null
    val ready = connected && live.mlStatus == MlReadingStatus.Ready
    val speed = live.measuredMps.takeIf { ready }
    val status = when {
        !pod.connected -> localized("포드 연결 끊김", "Pod disconnected")
        unsupported != null -> localized("지원하지 않는 주파수", "Unsupported sample rate") +
            formatUs(" · %.0f Hz", unsupported)
        else -> when (live.mlStatus) {
            MlReadingStatus.Stairs -> localized("계단 운동 측정 중", "Recording stairs")
            MlReadingStatus.Ready -> localized("측정 중", "Measuring")
            MlReadingStatus.Collecting -> localized("센서 데이터 수집 중", "Collecting sensor data") +
                " · ${live.mlCollectedSeconds}/8 s"
            MlReadingStatus.Unavailable -> localized("모델 사용 불가", "Model unavailable")
            MlReadingStatus.InferenceFailed -> localized("모델 예측 실패", "Prediction failed")
            MlReadingStatus.Interrupted -> if (live.mlCollectedSeconds in 1..7) {
                localized("센서 신호 복구 중", "Rebuilding after signal loss") + " · ${live.mlCollectedSeconds}/8 s"
            } else localized("센서 신호 끊김", "Sensor signal interrupted")
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
        ) {
            Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(localized("추정 속도", "Estimated speed"), style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        speed?.let { formatUs("%.2f", it * 3.6) } ?: "—",
                        style = MaterialTheme.typography.displayLarge,
                        fontWeight = FontWeight.Bold,
                        color = HeroAccent,
                        modifier = Modifier.alignByBaseline(),
                    )
                    Text("km/h", modifier = Modifier.alignByBaseline())
                }
                Text(status, style = MaterialTheme.typography.bodyMedium)
                if (connected && (live.mlStatus == MlReadingStatus.Collecting ||
                        live.mlStatus == MlReadingStatus.Interrupted && live.mlCollectedSeconds in 1..7)) {
                    LinearProgressIndicator(
                        progress = { live.mlCollectedSeconds.coerceIn(0, 8) / 8f },
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    )
                }
                if (!pod.connected) {
                    Button(onClick = onDevices) { Text(localized("포드 연결", "Connect pod")) }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LiveMetric(Modifier.weight(1f), localized("페이스", "Pace"), speed?.let(::pace)?.removeSuffix(" /km")?.ifEmpty { null }, "min/km")
            LiveMetric(
                Modifier.weight(1f), localized("추정 경사", "Estimated grade"),
                live.mlSettingGradePct.takeIf { ready }?.let { formatUs("%.2f", it) }, "%",
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LiveMetric(Modifier.weight(1f), localized("심박수", "Heart rate"), pulse?.toString(), "bpm")
            LiveMetric(
                Modifier.weight(1f), localized("케이던스", "Cadence"),
                live.cadenceSpm.takeIf { connected }?.let { formatUs("%.0f", it) }, "spm",
            )
        }
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) localized("측정 상세 숨기기", "Hide details") else localized("측정 상세 보기", "Show details"))
        }
        if (expanded) {
            HorizontalDivider()
            Text(localized("활동 분류", "Activity") + " · " + (training.detectedMotion?.title ?: "—"))
            Text(localized("실험 동작", "Experimental gait") + " · " + (live.experimentalGait ?: "—"))
            live.experimentalGaitSupport?.let { Text(localized("학습 동작", "Trained movements") + " · " + it) }
            Text(localized("걸음", "Steps") + " · ${live.strides}")
            Text(formatUs("ODR %.2f Hz", live.odrHz) + if (live.odrConverged) "" else localized(" (추정 중)", " (estimating)"))
            Text(localized("유실 패킷", "Lost packets") + " · ${live.lostPackets}")
            Text(localized("오버런", "Overruns") + " · ${live.overruns}")
        }
    }
}

@Composable
private fun LiveMetric(modifier: Modifier, label: String, value: String?, unit: String) {
    Card(modifier) {
        Column(Modifier.padding(14.dp)) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Text(value ?: "—", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
            Text(unit, style = MaterialTheme.typography.bodySmall)
        }
    }
}
