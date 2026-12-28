package com.openrunpod.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openrunpod.data.SessionSummary
import com.openrunpod.pipeline.ActivityRecordResult
import com.openrunpod.pipeline.ActivityTargetBlock
import com.openrunpod.pipeline.SpeedReplayPoint
import com.openrunpod.platform.formatUs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.roundToLong

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun ActivityRecordDialog(vm: MainViewModel, session: SessionSummary, onClose: () -> Unit) {
    var result by remember(session.id) { mutableStateOf<ActivityRecordResult?>(null) }
    val replayed = remember(session.id) { mutableStateListOf<SpeedReplayPoint>() }
    var replaying by remember(session.id) { mutableStateOf(false) }
    var error by remember(session.id) { mutableStateOf<String?>(null) }
    var selectedStart by remember(session.id) { mutableStateOf<Long?>(null) }
    var saving by remember(session.id) { mutableStateOf(false) }
    var saveError by remember(session.id) { mutableStateOf<String?>(null) }
    val training by vm.mlTrainingStatus.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    LaunchedEffect(session.id) {
        try {
            val recorded = vm.loadActivityRecord(session.id)
            result = recorded
            if (recorded.measurements.none { it.speedKmh != null } && session.hasRaw) {
                replaying = true
                vm.replayActivitySpeeds(session.id).collect { replayed.add(it) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: localized("활동 기록을 읽지 못했습니다.", "Could not read activity.")
        } finally {
            replaying = false
        }
    }
    val loaded = result
    val points = if (loaded?.measurements?.any { it.speedKmh != null } == true) loaded.measurements else replayed
    val blocks = loaded?.blocks.orEmpty()
    val duration = maxOf(loaded?.durationMs ?: session.durationMs ?: 0L,
        ((points.lastOrNull()?.seconds ?: 0.0) * 1000).roundToLong())
    val selected = blocks.firstOrNull { it.startMs == selectedStart }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.padding(horizontal = 12.dp).widthIn(max = 600.dp).fillMaxWidth().fillMaxHeight(.9f),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(localized("활동 수행 블록", "Activity blocks"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = onClose) { Text(localized("닫기", "Close")) }
                }
                HorizontalDivider()
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    item {
                        Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(session.name, style = MaterialTheme.typography.titleMedium)
                            Text(localized("총 수행 시간 ${formatActivityTime(duration)}", "Duration ${formatActivityTime(duration)}"), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    item {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            GraphLegend(localized("목표 블록", "Targets"), MaterialTheme.colorScheme.tertiary.copy(alpha = .5f))
                            GraphLegend(localized("측정 속도 (km/h)", "Speed (km/h)"), MaterialTheme.colorScheme.primary)
                            GraphLegend(localized("학습 제외", "Excluded"), MaterialTheme.colorScheme.outline)
                        }
                        ActivitySpeedGraph(blocks, points, duration, selectedStart) { saveError = null; selectedStart = it }
                        if (loaded == null && error == null) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(localized("기록 불러오는 중", "Loading record"), style = MaterialTheme.typography.bodySmall)
                        } else if (replaying) {
                            val fraction = if (duration > 0) ((replayed.lastOrNull()?.seconds ?: 0.0) * 1000 / duration).toFloat().coerceIn(0f, 1f) else 0f
                            LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                            Text(localized("저장된 측정값이 없어 원시 IMU에서 순차 계산 중", "Calculating speed from raw IMU data because no readings were saved"), style = MaterialTheme.typography.bodySmall)
                        } else if (points.none { it.speedKmh != null } && error == null) {
                            Text(localized("표시할 측정 속도 기록이 없습니다.", "No recorded speed readings."), style = MaterialTheme.typography.bodySmall)
                        } else if (replayed.isNotEmpty()) {
                            Text(localized("현재 모델로 다시 계산한 속도", "Speed recalculated with the current model"), style = MaterialTheme.typography.bodySmall)
                        }
                        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    }
                    if (blocks.isNotEmpty()) {
                        item {
                            Text(localized("수행 블록", "Blocks"), style = MaterialTheme.typography.titleMedium)
                            Text(localized("그래프 또는 블록을 눌러 학습 제외 설정", "Tap the graph or a block to exclude it from training"), style = MaterialTheme.typography.bodySmall)
                        }
                        itemsIndexed(blocks, key = { _, block -> block.startMs }) { index, block ->
                            val mean = blockMean(block, points)
                            Row(
                                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .55f),
                                    RoundedCornerShape(8.dp)).clickable { saveError = null; selectedStart = block.startMs }.padding(10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.width(5.dp).height(34.dp).background(
                                    if (block.excluded) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.tertiary,
                                    RoundedCornerShape(3.dp),
                                ))
                                Column(Modifier.weight(1f)) {
                                    Text(localized("블록 ${index + 1} · ${formatActivityTime(block.startMs)} – ${formatActivityTime(block.endMs)}", "Block ${index + 1} · ${formatActivityTime(block.startMs)} – ${formatActivityTime(block.endMs)}"),
                                        style = MaterialTheme.typography.labelMedium)
                                    Text(block.speedKmh?.let { formatUs(localized("목표 %.1f km/h", "Target %.1f km/h"), it) } ?: localized("목표 속도 없음", "No target speed"))
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(mean?.let { formatUs("%.1f km/h", it) } ?: "—")
                                    Text(if (block.excluded) localized("학습 제외", "Excluded") else localized("측정 평균", "Mean speed"), style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    } else if (loaded != null) {
                        item { Text(localized("저장된 목표 블록이 없는 활동입니다.", "No target blocks saved for this activity."), style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }
    }
    selected?.let { block ->
        AlertDialog(
            onDismissRequest = { if (!saving) { selectedStart = null; saveError = null } },
            title = { Text(localized("수행 블록 ${blocks.indexOf(block) + 1}", "Block ${blocks.indexOf(block) + 1}")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${formatActivityTime(block.startMs)} – ${formatActivityTime(block.endMs)}")
                    Text(block.speedKmh?.let { formatUs(localized("목표 %.1f km/h", "Target %.1f km/h"), it) } ?: localized("목표 속도 없음", "No target speed"))
                    blockMean(block, points)?.let { Text(formatUs(localized("측정 평균 %.1f km/h", "Mean speed %.1f km/h"), it)) }
                    Row(
                        Modifier.fillMaxWidth().toggleable(value = block.excluded, enabled = !training.busy && !saving, role = Role.Checkbox) { checked ->
                            saving = true
                            saveError = null
                            scope.launch {
                                try {
                                    val updated = vm.setActivityBlockExcluded(session.id, block.startMs, checked)
                                    result = result?.let { current ->
                                        current.copy(blocks = current.blocks.map { it.copy(excluded = it.startMs in updated) })
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    saveError = failure.message ?: localized("학습 제외 설정을 저장하지 못했습니다.", "Could not save training exclusions.")
                                } finally {
                                    saving = false
                                }
                            }
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = block.excluded, onCheckedChange = null, enabled = !training.busy && !saving,
                            modifier = Modifier.padding(end = 8.dp))
                        Text(localized("학습용 데이터로 제외", "Exclude from training"))
                    }
                    Text(if (training.busy) localized("학습 중에는 설정을 변경할 수 없습니다.", "Settings are locked during training.")
                        else localized("제외 설정 변경 후 완전 재학습에 반영됩니다.", "Changes apply on full retraining."), style = MaterialTheme.typography.bodySmall)
                    saveError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = { TextButton(enabled = !saving, onClick = { selectedStart = null; saveError = null }) { Text(localized("닫기", "Close")) } },
        )
    }
}

private fun blockMean(block: ActivityTargetBlock, points: List<SpeedReplayPoint>): Double? =
    points.asSequence().filter { it.seconds * 1000 >= block.startMs && it.seconds * 1000 < block.endMs }
        .mapNotNull { it.speedKmh }.average().takeIf(Double::isFinite)

@Composable
private fun GraphLegend(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(10.dp).background(color, RoundedCornerShape(2.dp)))
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun ActivitySpeedGraph(
    blocks: List<ActivityTargetBlock>,
    points: List<SpeedReplayPoint>,
    durationMs: Long,
    selectedStart: Long?,
    onSelect: (Long) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val maxSpeed = maxOf(blocks.mapNotNull { it.speedKmh }.maxOrNull() ?: 0.0,
        points.mapNotNull { it.speedKmh }.maxOrNull() ?: 0.0)
    val scale = maxOf(5.0, ceil(maxSpeed / 5.0) * 5.0)
    val duration = durationMs.coerceAtLeast(1)
    Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Column(Modifier.width(32.dp).height(185.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Text(formatUs("%.0f", scale), style = MaterialTheme.typography.labelSmall)
            Text(formatUs("%.1f", scale / 2).trimEnd('0').trimEnd('.'), style = MaterialTheme.typography.labelSmall)
            Text("0", style = MaterialTheme.typography.labelSmall)
        }
        Column(Modifier.weight(1f)) {
            Canvas(
                Modifier.fillMaxWidth().height(185.dp)
                    .semantics { contentDescription = localized("목표 블록과 측정 속도 그래프", "Target blocks and measured speed") }
                    .pointerInput(blocks, duration) {
                        detectTapGestures { tap ->
                            val time = tap.x / size.width * duration
                            blocks.firstOrNull { time >= it.startMs && (time < it.endMs || it == blocks.last() && time <= it.endMs) }?.let { onSelect(it.startMs) }
                        }
                    },
            ) {
                fun x(ms: Double) = (ms / duration * size.width).toFloat().coerceIn(0f, size.width)
                fun y(speed: Double) = (size.height * (1 - speed / scale)).toFloat().coerceIn(0f, size.height)
                for (tick in listOf(0.0, scale / 2, scale)) {
                    drawLine(colors.outlineVariant, Offset(0f, y(tick)), Offset(size.width, y(tick)), 1.dp.toPx())
                }
                for (block in blocks) {
                    val left = x(block.startMs.toDouble())
                    val right = x(block.endMs.toDouble())
                    val top = y(block.speedKmh ?: 0.0)
                    val color = if (block.excluded) colors.outline else colors.tertiary
                    val height = (size.height - top).coerceAtLeast(6.dp.toPx())
                    val actualTop = size.height - height
                    drawRect(color.copy(alpha = if (block.excluded) .14f else .27f),
                        Offset(left, actualTop), Size((right - left).coerceAtLeast(0f), height))
                    drawLine(color, Offset(left, actualTop), Offset(right, actualTop), 2.dp.toPx())
                    drawLine(colors.outlineVariant, Offset(left, 0f), Offset(left, size.height), 1.dp.toPx())
                    if (block.excluded) clipRect(left, actualTop, right, size.height) {
                        var offset = left - height
                        while (offset < right) {
                            drawLine(color.copy(alpha = .65f), Offset(offset, size.height),
                                Offset(offset + height, actualTop), 1.dp.toPx())
                            offset += 8.dp.toPx()
                        }
                    }
                    if (block.startMs == selectedStart) drawRect(colors.primary, Offset(left, 0f),
                        Size((right - left).coerceAtLeast(0f), size.height), style = Stroke(2.dp.toPx()))
                }
                var previous: SpeedReplayPoint? = null
                for (point in points) {
                    val speed = point.speedKmh
                    if (speed == null || point.isGap) {
                        previous = null
                        continue
                    }
                    val prior = previous
                    if (prior != null && point.seconds - prior.seconds in 0.0..5.0) {
                        drawLine(colors.primary, Offset(x(prior.seconds * 1000), y(requireNotNull(prior.speedKmh))),
                            Offset(x(point.seconds * 1000), y(speed)), 2.dp.toPx())
                    } else drawCircle(colors.primary, 1.5.dp.toPx(), Offset(x(point.seconds * 1000), y(speed)))
                    previous = point
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("0:00", style = MaterialTheme.typography.labelSmall)
                Text(formatActivityTime(duration / 2), style = MaterialTheme.typography.labelSmall)
                Text(formatActivityTime(durationMs), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private fun formatActivityTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return formatUs("%d:%02d", seconds / 60, seconds % 60)
}
