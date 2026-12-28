@file:Suppress("ktlint:standard:function-naming")

package com.openrunpod.ui

import com.openrunpod.platform.elapsedRealtimeMs
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.algo.HeartRateHistory
import com.openrunpod.algo.HeartRateReading
import com.openrunpod.ble.HeartRateScanState
import com.openrunpod.ble.HeartRateState
import com.openrunpod.ble.active
import kotlinx.coroutines.delay

@Composable
internal fun HeartRateConnectionSection(vm: MainViewModel) {
    val state by vm.heartRate.collectAsStateWithLifecycle()
    val scan by vm.heartRateScan.collectAsStateWithLifecycle()
    var pickerOpen by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val requestNotifications = rememberNotificationPermissionRequest()
    val requestPermission = rememberBluetoothPermissionRequest { granted ->
        if (granted) {
            pickerOpen = true
            vm.searchHeartRateDevices()
        } else {
            error = localized("심박계를 검색하려면 주변 기기 권한을 허용하세요.", "Allow nearby device access to scan for heart rate monitors.")
        }
    }
    DisposableEffect(vm) { onDispose { vm.stopHeartRateScan() } }

    Column {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(localized("심박계", "Heart rate monitor"), style = MaterialTheme.typography.titleMedium)
                Text(
                    when (val current = state) {
                        HeartRateState.Idle -> localized("연결 안 됨", "Disconnected")
                        is HeartRateState.Connecting -> localized("${current.device.name} 연결 중…", "Connecting to ${current.device.name}…")
                        is HeartRateState.Connected -> current.device.name
                        is HeartRateState.Reconnecting -> localized("${current.device.name} 재연결 중…", "Reconnecting to ${current.device.name}…")
                        is HeartRateState.Failed -> current.message
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state is HeartRateState.Failed) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.active) {
                TextButton(onClick = vm::disconnectHeartRate) { Text(localized("심박계 해제", "Disconnect")) }
            } else {
                OutlinedButton(onClick = {
                    error = null
                    requestPermission()
                }) { Text(localized("심박계 연결", "Connect monitor")) }
            }
            TipPopup(
                title = localized("심박계 연결", "Connect a heart rate monitor"),
                text = localized("심박계를 착용하고 깨워 주세요. 표준 Bluetooth LE 심박 서비스를 지원하는 기기를 검색합니다.", "Wear and wake your monitor. The scan looks for devices with the standard Bluetooth LE heart rate service."),
            )
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
    if (pickerOpen) {
        AlertDialog(
            onDismissRequest = {
                pickerOpen = false
                vm.stopHeartRateScan()
            },
            title = { Text(localized("심박계 선택", "Select a monitor")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val devices =
                        when (val current = scan) {
                            is HeartRateScanState.Searching -> current.devices
                            is HeartRateScanState.Finished -> current.devices
                            else -> emptyList()
                        }
                    when (val current = scan) {
                        is HeartRateScanState.Searching -> Text(localized("검색 중…", "Scanning…"))
                        is HeartRateScanState.Failed -> Text(current.message, color = MaterialTheme.colorScheme.error)
                        is HeartRateScanState.Finished -> if (devices.isEmpty()) Text(localized("찾은 심박계가 없습니다.", "No heart rate monitors found."))
                        else -> Unit
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    devices.forEach { device ->
                        TextButton(onClick = {
                            error = null
                            if (vm.connectHeartRate(device.address)) {
                                pickerOpen = false
                                vm.stopHeartRateScan()
                                requestNotifications()
                            } else {
                                error = localized("주변 기기 권한을 확인하고 다시 연결하세요.", "Check nearby device permissions and reconnect.")
                            }
                        }) {
                            Column {
                                Text(device.name)
                                Text(device.address, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    error = null
                    vm.searchHeartRateDevices()
                }) { Text(localized("다시 검색", "Scan again")) }
            },
            dismissButton = {
                TextButton(onClick = {
                    pickerOpen = false
                    vm.stopHeartRateScan()
                }) { Text(localized("닫기", "Close")) }
            },
        )
    }
}

@Composable
internal fun HeartRateChart(readings: List<HeartRateReading>) {
    val clock by produceState(elapsedRealtimeMs()) {
        while (true) {
            value = elapsedRealtimeMs()
            delay(1_000)
        }
    }
    val now = maxOf(clock, readings.lastOrNull()?.elapsedMs ?: clock)
    val start = now - HeartRateHistory.WINDOW_MS
    val visible = readings.filter { it.elapsedMs >= start }
    val latest = visible.lastOrNull()
    val bpm = latest?.bpm?.takeIf { now - latest.elapsedMs <= HeartRateHistory.STALE_MS }
    val values = visible.mapNotNull { it.bpm }
    val minimum = minOf(40, values.minOrNull() ?: 40)
    val maximum = maxOf(200, values.maxOrNull() ?: 200)
    val plot = MaterialTheme.colorScheme.surface
    val grid = MaterialTheme.colorScheme.outlineVariant
    val trace = MaterialTheme.colorScheme.primary
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(localized("심박", "Heart rate"), style = MaterialTheme.typography.titleMedium)
                Text("$minimum–$maximum bpm", style = MaterialTheme.typography.labelSmall)
            }
            Text(bpm?.let { "$it bpm" } ?: "— bpm", style = MaterialTheme.typography.titleLarge)
            TipPopup(
                title = localized("심박 그래프", "Heart rate graph"),
                text = localized("최근 2분간 수신된 심박수입니다. 세로축은 분당 박동수(bpm)를 나타냅니다.", "Heart rate received over the last 2 minutes. The vertical axis shows beats per minute (bpm)."),
            )
        }
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(108.dp)
                .background(plot)
                .clipToBounds()
                .semantics {
                    contentDescription = if (bpm == null) {
                        localized("최근 2분 심박 그래프. 수신 없음", "Heart rate over 2 minutes. No current reading.")
                    } else {
                        localized("최근 2분 심박 그래프. 현재 $bpm bpm", "Heart rate over 2 minutes. Current rate $bpm bpm")
                    }
                },
        ) {
            val padding = 8.dp.toPx()

            fun project(reading: HeartRateReading) =
                Offset(
                    padding + ((reading.elapsedMs - start).toFloat() / HeartRateHistory.WINDOW_MS) * (size.width - 2 * padding),
                    size.height - padding - ((reading.bpm!! - minimum).toFloat() / (maximum - minimum)) * (size.height - 2 * padding),
                )
            for (tick in 0..4) {
                val y = padding + (size.height - 2 * padding) * tick / 4
                drawLine(grid, Offset(padding, y), Offset(size.width - padding, y))
            }
            visible.zipWithNext().forEach { (a, b) ->
                if (a.bpm != null && b.bpm != null && b.elapsedMs - a.elapsedMs <= HeartRateHistory.STALE_MS) {
                    drawLine(trace, project(a), project(b), 2.dp.toPx(), StrokeCap.Round)
                }
            }
            visible.filter { it.bpm != null }.forEach { drawCircle(trace, 2.dp.toPx(), project(it)) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(localized("2분 전", "2 min ago"), style = MaterialTheme.typography.labelSmall)
            Text(localized("현재", "Now"), style = MaterialTheme.typography.labelSmall)
        }
        if (bpm == null) {
            Text(
                if (latest?.sensorContact == false) localized("심박계 착용 상태를 확인하세요.", "Check the fit of your monitor.") else localized("심박 수신 대기 중", "Waiting for heart rate"),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
