package com.openrunpod.ui

import com.openrunpod.platform.formatUs
import com.openrunpod.platform.elapsedRealtimeMs
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.openrunpod.algo.LevelMeter
import com.openrunpod.algo.LevelReading
import com.openrunpod.algo.LevelZero
import com.openrunpod.algo.levelGradePercent
import kotlinx.coroutines.delay
import kotlin.math.abs

@Composable
internal fun LevelScreen() {
    val levelSettings = rememberPhoneLevelSettings()
    var zeros by remember(levelSettings) { mutableStateOf(levelSettings.load()) }
    var reading by remember { mutableStateOf<LevelReading?>(null) }
    var candidate by remember { mutableStateOf<LevelZero?>(null) }
    var available by remember { mutableStateOf(true) }
    var lastEvent by remember { mutableStateOf(0L) }
    var notice by remember { mutableStateOf<String?>(null) }
    val rotation = phoneDisplayRotation()
    var meter by remember { mutableStateOf(LevelMeter()) }
    var previousTime by remember { mutableLongStateOf(0L) }
    BindPhoneMotion(
        active = true,
        onStart = {
            meter = LevelMeter()
            previousTime = 0L
            available = it
        },
        onSample = { x, y, z, time ->
            val raw = meter.update(x, y, z, time)
            val previous = reading
            val alpha = ((time - previousTime) / (150.0 + time - previousTime)).coerceIn(0.0, 1.0)
            reading = if (raw != null && previous?.face == raw.face) {
                raw.copy(x = previous.x + alpha * (raw.x - previous.x), y = previous.y + alpha * (raw.y - previous.y))
            } else raw
            previousTime = time
            candidate = meter.calibration()
            lastEvent = elapsedRealtimeMs()
        },
        onStop = {
            reading = null
            candidate = null
            lastEvent = 0L
        },
    )
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            if (lastEvent != 0L && elapsedRealtimeMs() - lastEvent > 1500) {
                reading = null
                candidate = null
            }
        }
    }

    val raw = reading
    val calibrated = raw?.let { zeros[it.face] }
    val current = raw?.corrected(calibrated ?: LevelZero())
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(localized("수평계", "Level"), style = MaterialTheme.typography.titleLarge)
                    TipPopup(
                        title = localized("수평계 사용법", "Using the level"),
                        text = localized("휴대폰을 눕히면 가로·세로 두 축, 옆면으로 세우면 한 축을 표시합니다. ", "Lay the phone flat for two axes or stand it on its edge for one. ") +
                            localized("경사율 = tan(각도) × 100. 양수는 화면의 오른쪽 또는 위쪽이 높다는 뜻이며, ", "Grade = tan(angle) × 100. Positive means the right or top of the screen is higher. ") +
                            localized("중앙 표시 범위는 ±10°입니다.", "The center covers ±10°."),
                    )
                }
                if (current == null) {
                    LevelBubble(null, null)
                    Text(
                        if (available) localized("센서 측정 대기 중 · 휴대폰을 가만히 놓아 주세요.", "Waiting for readings · Keep the phone still.")
                        else localized("이 단말에서는 수평계 센서를 사용할 수 없습니다.", "This device has no level sensor."),
                    )
                } else {
                    Text(if (current.flat) localized("바닥 · 가로 / 세로", "Flat · X / Y") else localized("옆면 · 수평", "Edge · Level"), style = MaterialTheme.typography.labelLarge)
                    val (x, y) = current.screen(rotation)
                    val edge = current.edgeAngle(rotation)
                    LevelBubble(if (current.flat) x else edge, if (current.flat) y else null)
                    if (current.flat) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            LevelValue(localized("가로", "X axis"), x, Modifier.weight(1f))
                            LevelValue(localized("세로", "Y axis"), y, Modifier.weight(1f))
                        }
                    } else {
                        LevelValue(localized("수평", "Level"), edge)
                    }
                    Text(
                        if (calibrated != null) localized("현재 면의 영점 보정 적용 중", "Zero offset applied") else localized("현재 면 · 보정 전", "Uncalibrated"),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(localized("수평계 보정", "Calibrate level"), style = MaterialTheme.typography.titleMedium)
            Text(
                localized("수평인 기준면에 휴대폰을 놓고 1초 이상 가만히 둔 뒤 보정하면 현재 자세를 0°로 저장합니다. 각 면은 별도로 보정할 수 있습니다.", "Place the phone on a level surface. Hold still for at least a second, then calibrate to save this position as 0°. Calibrate each face separately."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                modifier = Modifier.weight(1f),
                enabled = raw != null && candidate != null,
                onClick = {
                    val face = reading?.face
                    val zero = candidate
                    if (face != null && zero != null) {
                        levelSettings.save(face, zero)
                        zeros = zeros + (face to zero)
                        notice = if (reading?.flat == true) localized("현재 바닥 자세의 두 축을 보정했습니다.", "Both axes calibrated.") else localized("현재 옆면의 한 축만 보정했습니다.", "Edge axis calibrated.")
                    }
                },
            ) {
                Text(
                    when (raw?.flat) {
                        true -> localized("두 축 보정", "Calibrate both axes")
                        false -> localized("한 축 보정", "Calibrate one axis")
                        null -> localized("영점 보정", "Set zero")
                    },
                )
            }
            OutlinedButton(
                modifier = Modifier.weight(1f),
                enabled = calibrated != null,
                onClick = {
                    reading?.face?.let { face ->
                        levelSettings.clear(face)
                        zeros = zeros - face
                        notice = localized("현재 면의 보정을 초기화했습니다.", "Calibration reset for this face.")
                    }
                },
            ) { Text(localized("이 면 초기화", "Reset this face")) }
            TipPopup(
                title = localized("영점 보정", "Set zero"),
                text = localized("평평한 기준면에 놓고 1초 이상 가만히 둔 뒤 보정하세요. 현재 자세를 0°로 저장합니다. ", "Keep the phone still on a level surface for at least a second, then calibrate to save this position as 0°. ") +
                    localized("각 면의 보정값은 별도로 저장되며 앱을 다시 열어도 유지됩니다. 옆면 보정은 그 면의 한 축에만 적용됩니다.", "Each face retains its own calibration after restarting the app. Edge calibration applies to one axis only."),
            )
        }
        if (raw != null && candidate == null) Text(localized("보정하려면 움직이지 않고 잠시 기다려 주세요.", "Hold still to calibrate."), style = MaterialTheme.typography.bodySmall)
        notice?.let { Text(it) }
    }
}

@Composable
private fun LevelValue(label: String, angle: Double, modifier: Modifier = Modifier) {
    val roundedAngle = if (abs(angle) < 0.05) 0.0 else angle
    val grade = levelGradePercent(angle).let { if (abs(it) < 0.05) 0.0 else it }
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text(formatUs("%+.1f°", roundedAngle), style = MaterialTheme.typography.headlineMedium)
        Text(formatUs("%+.1f%%", grade), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun LevelBubble(x: Double?, y: Double?) {
    val radial = x == null || y != null
    val level = x != null && abs(x) < 0.2 && (y == null || abs(y) < 0.2)
    val color = if (level) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.outlineVariant
    Canvas(
        Modifier.fillMaxWidth().height(if (radial) 200.dp else 96.dp)
            .semantics { contentDescription = when {
                x == null -> localized("수평계 측정값 없음", "No level reading")
                level -> localized("수평 상태", "Level")
                else -> localized("기울어진 상태", "Tilted")
            } },
    ) {
        val radius = 18.dp.toPx()
        val span = if (!radial) size.width / 2 - radius - 8.dp.toPx() else minOf(size.width, size.height) / 2 - radius - 8.dp.toPx()
        if (!radial) {
            drawRoundRect(track, Offset(center.x - span - radius, center.y - radius * 1.5f), Size((span + radius) * 2, radius * 3), androidx.compose.ui.geometry.CornerRadius(radius), style = Stroke(2.dp.toPx()))
        } else {
            drawCircle(track, span + radius, style = Stroke(2.dp.toPx()))
            drawCircle(track, (span + radius) * 0.7f, style = Stroke(1.dp.toPx()))
            drawCircle(track, (span + radius) * 0.4f, style = Stroke(1.dp.toPx()))
        }
        drawLine(track, Offset(center.x - span, center.y), Offset(center.x + span, center.y), 1.dp.toPx())
        if (radial) drawLine(track, Offset(center.x, center.y - span), Offset(center.x, center.y + span), 1.dp.toPx())
        drawCircle(track, radius + 4.dp.toPx(), style = Stroke(2.dp.toPx()))
        // Bubble travels toward the higher side; clamp radially in two-axis mode.
        if (x == null) return@Canvas
        var dx = (x / 10).toFloat()
        var dy = -((y ?: 0.0) / 10).toFloat()
        val distance = kotlin.math.sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
        dx /= distance
        dy /= distance
        drawCircle(color, radius, Offset(center.x + dx * span, center.y + dy * span))
    }
}
