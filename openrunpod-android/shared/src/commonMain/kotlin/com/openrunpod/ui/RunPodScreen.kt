package com.openrunpod.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.ble.HeartRateState
import com.openrunpod.ble.PodConnectionStatus
import com.openrunpod.protocol.RawImuSample
import com.openrunpod.platform.formatUs
import kotlin.math.roundToInt

@Composable
internal fun RunPodScreen(vm: MainViewModel) {
    val pod by vm.podConnection.collectAsStateWithLifecycle()
    val heartRate by vm.heartRate.collectAsStateWithLifecycle()
    val training by vm.imuTraining.collectAsStateWithLifecycle()
    val runningProgram by vm.programRunning.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PodConnectionSection(vm, pod)
        live.unsupportedOdrHz?.let {
            Text(formatUs(localized("지원하지 않는 풋팟 ODR %.1f Hz · 800Hz대 펌웨어를 사용하세요.", "Unsupported pod ODR %.1f Hz · Use 800 Hz firmware."), it), color = MaterialTheme.colorScheme.error)
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HeartRateConnectionSection(vm)
                (heartRate as? HeartRateState.Connected)?.let { HeartRateChart(it.history) }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(localized("트레드밀 기본 경사", "Treadmill base grade"), style = MaterialTheme.typography.titleMedium)
                Text(localized("트레드밀을 0%로 맞추고 수평계로 잰 벨트 각도를 입력하세요. 앞쪽이 높으면 양수입니다.", "Set the treadmill to 0% and measure the belt angle with the level. Use a positive angle if the front is higher."))
                TreadmillDeckAngleInput(vm, enabled = !training.busy && !runningProgram && live.workoutRawSession == null)
            }
        }
        RawImuSection(vm, pod.connected)
    }
}

@Composable
private fun TreadmillDeckAngleInput(vm: MainViewModel, enabled: Boolean) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val savedDeck = formatUs("%.2f", settings.measurement.deckAngleDegrees)
    var deckText by rememberSaveable(savedDeck) { mutableStateOf(savedDeck) }
    val deck = deckText.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in -5.0..5.0 }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = deckText,
            onValueChange = { deckText = it },
            label = { Text(localized("기본 벨트 각도 (°)", "Base belt angle (°)")) },
            singleLine = true,
            enabled = enabled,
            isError = deck == null,
            supportingText = if (deck == null) ({ Text("-5°~5°") }) else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.weight(1f),
        )
        OutlinedButton(enabled = deck != null && deckText != savedDeck && enabled,
            onClick = { deck?.let(vm::setDeckAngleDegrees) }) { Text(localized("저장", "Save")) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PodConnectionSection(vm: MainViewModel, pod: PodConnectionStatus) {
    val connectBle = rememberPodConnectAction(vm)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(localized("포드 연결", "Pod connection"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            Text(
                if (pod.isBle) "BLE · ${pod.text}" else localized("BLE · 연결 안 됨", "BLE · Disconnected"),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (!pod.isBle) Text(pod.text, style = MaterialTheme.typography.bodyMedium)
            if (pod.isBle && pod.connected) {
                val rate = pod.bleSamplesPerSecond
                Text(
                    if (rate == null) localized("BLE 수신율 측정 중…", "Measuring BLE rate…") else
                        localized("BLE 수신 ${rate.roundToInt()} Hz · 833 Hz 기준 ${(rate * 100 / 833).roundToInt()}%", "BLE ${rate.roundToInt()} Hz · ${(rate * 100 / 833).roundToInt()}% of 833 Hz"),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            pod.battery?.let { battery ->
                val level = when {
                    battery.percent == null -> localized("잔량 확인 전", "Unknown")
                    battery.usbPowered -> localized("최근 측정 약 ${battery.percent}%", "Last reading ~${battery.percent}%")
                    else -> localized("약 ${battery.percent}%", "~${battery.percent}%")
                }
                val power = when {
                    battery.charging -> localized("충전 중", "Charging")
                    battery.usbPowered -> localized("USB 전원 · 충전 안 함", "USB power · Idle")
                    else -> localized("배터리로 동작 중", "On battery")
                }
                Text(localized("배터리 $level · $power", "Battery $level · $power"), style = MaterialTheme.typography.bodyMedium)
            }
            if (pod.active) {
                OutlinedButton(onClick = vm::disconnect) { Text(localized("포드 해제", "Disconnect")) }
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = connectBle) { Text(localized("BLE로 포드 연결", "Connect via BLE")) }
                    OutlinedButton(onClick = vm::connectUsb) { Text(localized("USB로 포드 연결", "Connect via USB")) }
                }
            }
            if (!pod.connected) {
                Text(localized("포드를 연결하면 실시간 학습과 측정을 사용할 수 있습니다.", "Connect the pod for live training and measurements."), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun RawImuSection(vm: MainViewModel, connected: Boolean) {
    val samples by vm.rawImuSamples.collectAsStateWithLifecycle()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(localized("포드 Raw 값", "Raw pod data"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            if (!connected || samples.isEmpty()) {
                Text(if (connected) localized("6축 데이터 수신 대기 중…", "Waiting for 6-axis data…") else localized("포드를 연결하면 6축 값이 표시됩니다.", "Connect the pod to see 6-axis data."))
            } else {
                Text(localized("수신 센서 카운트 (LSB)", "Sensor counts (LSB)"), style = MaterialTheme.typography.bodySmall)
                val data = remember(samples) { formatRawImuSamples(samples) }
                Text(
                    data,
                    Modifier.horizontalScroll(rememberScrollState()),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    softWrap = false,
                )
            }
        }
    }
}

private fun formatRawImuSamples(samples: List<RawImuSample>) = buildString {
    fun cell(value: Any, width: Int = 7) {
        append(value.toString().padStart(width))
    }
    cell("INDEX", width = 10)
    for (axis in listOf("GX", "GY", "GZ", "AX", "AY", "AZ")) cell(axis)
    for (sample in samples.asReversed()) {
        appendLine()
        cell(sample.index, width = 10)
        cell(sample.gx)
        cell(sample.gy)
        cell(sample.gz)
        cell(sample.ax)
        cell(sample.ay)
        cell(sample.az)
    }
}
