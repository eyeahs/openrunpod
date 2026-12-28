package com.openrunpod.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.openrunpod.data.SessionSummary
import com.openrunpod.ml.ML_MODEL_VERSION
import com.openrunpod.ml.StrideMotion
import com.openrunpod.ml.TreadmillIncline
import com.openrunpod.pipeline.SpeedReplaySeries
import com.openrunpod.pipeline.TrainingSpeedReplay
import com.openrunpod.platform.formatUs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong

@Composable
internal fun TrainingReplayDialog(vm: MainViewModel, session: SessionSummary, onClose: () -> Unit) {
    var attempt by remember(session.id) { mutableIntStateOf(0) }
    var result by remember(session.id, attempt) { mutableStateOf<Result<TrainingSpeedReplay>?>(null) }
    LaunchedEffect(session.id, attempt) {
        if (!session.isMlTraining && !session.hasRaw) return@LaunchedEffect
        result = try {
            Result.success(vm.replayTrainingSpeeds(session.id))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 600.dp).fillMaxWidth().fillMaxHeight(0.88f),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (session.isMlTraining) "학습 기록 재생" else "활동 기록 재생", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = onClose) { Text("닫기") }
                }
                HorizontalDivider()
                val loaded = result
                when {
                    !session.isMlTraining && !session.hasRaw ->
                        Text("이 활동에는 재생할 원시 IMU 기록이 없습니다.", Modifier.padding(top = 12.dp))
                    loaded == null -> Row(
                        modifier = Modifier.padding(vertical = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(24.dp))
                        Text("원시 IMU 기록으로 속도를 계산하고 있습니다.")
                    }
                    loaded.isFailure -> {
                        Text(loaded.exceptionOrNull()?.localizedMessage ?: "기록을 재생하지 못했습니다.", Modifier.padding(top = 12.dp))
                        TextButton(onClick = { attempt++ }) { Text("다시 시도") }
                    }
                    else -> TrainingReplayResults(loaded.getOrThrow(), session, onRecalculate = { attempt++ })
                }
            }
        }
    }
}

@Composable
private fun TrainingReplayResults(replay: TrainingSpeedReplay, session: SessionSummary, onRecalculate: () -> Unit) {
    var position by remember(replay) { mutableDoubleStateOf(0.0) }
    var playing by remember(replay) { mutableStateOf(true) }
    LaunchedEffect(replay, playing) {
        if (!playing) return@LaunchedEffect
        while (position < replay.durationSeconds) {
            delay(100)
            position = (position + 0.1).coerceAtMost(replay.durationSeconds)
        }
        playing = false
    }

    val speedRange = remember(replay) {
        val speeds = replay.series.flatMap { series -> series.points.mapNotNull { it.speedKmh } } +
            listOfNotNull(replay.referenceKmh) + replay.targets.mapNotNull { it.speedKmh }
        val start = floor(minOf(0.0, speeds.minOrNull() ?: 0.0) / 5) * 5
        start..maxOf(start + 5, ceil((speeds.maxOrNull() ?: 0.0) / 5) * 5)
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(session.name, style = MaterialTheme.typography.titleMedium)
                session.trainingFoot?.let { Text("장착 발 ${it.label}", style = MaterialTheme.typography.bodySmall) }
                Text("기록", style = MaterialTheme.typography.labelLarge)
                val target = replay.targets.lastOrNull { it.seconds <= position }?.speedKmh
                Text(formatPredictionValues(target ?: replay.referenceKmh, replay.referenceGradePct, replay.cadenceRpm))
                replay.treadmillIncline?.let {
                    Text(treadmillInclineDescription(it), style = MaterialTheme.typography.bodySmall)
                }
                Text("ML 모델 v$ML_MODEL_VERSION", style = MaterialTheme.typography.labelLarge)
                Slider(
                    value = position.toFloat(),
                    onValueChange = {
                        playing = false
                        position = it.toDouble().coerceAtMost(replay.durationSeconds)
                    },
                    valueRange = 0f..replay.durationSeconds.toFloat(),
                    modifier = Modifier.semantics { contentDescription = "재생 위치" },
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = {
                        if (position >= replay.durationSeconds) position = 0.0
                        playing = !playing
                    }) {
                        Text(when {
                            playing -> "일시정지"
                            position >= replay.durationSeconds -> "처음부터"
                            else -> "재생"
                        })
                    }
                    Text(formatUs("  %.1f / %.1f초", position, replay.durationSeconds), Modifier.weight(1f))
                }
                Text(
                    formatUs("속도 축 %.0f~%.0f km/h", speedRange.start, speedRange.endInclusive) +
                        when {
                            replay.targets.any { it.speedKmh != null } -> " · 점선은 블록 목표 속도"
                            replay.referenceKmh != null -> " · 점선은 기준 속도"
                            else -> ""
                        },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        items(replay.series, key = { it.title }) { series ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HorizontalDivider()
                val current = series.points.lastOrNull { it.seconds <= position && position - it.seconds <= 5.0 }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Text(series.title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall)
                        TipPopup(title = series.title, text = series.detail, iconOnly = true)
                    }
                    if (series.unavailableReason == null && series.metrics == null) Text(current?.speedKmh?.let(::speedAndPace) ?: "—")
                }
                if (series.metrics != null && (series.unavailableReason == null || current?.metrics != null)) {
                    val values = formatPredictionValues(current?.speedKmh, current?.metrics?.gradePct, current?.metrics?.cadenceRpm)
                    Text("현재 $values", style = MaterialTheme.typography.bodyMedium)
                    current?.strideMotion?.let { Text(strideMotionDescription(it), style = MaterialTheme.typography.bodySmall) }
                }
                if (series.unavailableReason != null) {
                    Text(series.unavailableReason, style = MaterialTheme.typography.bodySmall)
                } else {
                    ReplayPlot(series, replay, speedRange, position)
                    val error = series.meanAbsoluteErrorKmh
                    val mean = series.meanKmh
                    val summary = listOfNotNull(
                        mean?.takeIf { series.metrics == null }?.let { formatUs("평균 %.2f km/h", it) },
                        error?.let { formatUs("속도 평균 절대 오차 %.2f km/h", it) },
                    )
                    if (summary.isNotEmpty()) Text(summary.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                }
                series.metrics?.let { metrics ->
                    Text("평균 ${formatPredictionValues(series.meanKmh, metrics.gradePct, metrics.cadenceRpm)}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HorizontalDivider()
                Text("ZUPT 러닝 다이내믹스", style = MaterialTheme.typography.titleSmall)
                val dynamics = replay.dynamics
                if (dynamics == null) {
                    Text("이 기록에서 유효한 걸음이 검출되지 않았습니다.", style = MaterialTheme.typography.bodySmall)
                } else {
                    val contact = dynamics.groundContactMs?.let { formatUs("%.0fms", it) } ?: "—"
                    Text(formatUs("한 걸음 %.2f m · 한 발 주기 이동 거리 %.2f m", dynamics.stepLengthM, dynamics.strideLengthM))
                    Text("추정 접지 시간 $contact", style = MaterialTheme.typography.bodySmall)
                    Text(formatUs("발 수직 움직임 %.1fcm · 발 수직 비율 %.1f%%",
                        dynamics.footVerticalM * 100.0, dynamics.footVerticalRatioPct))
                }
            }
        }
        item { TextButton(onClick = onRecalculate) { Text("다시 계산") } }
    }
}

private fun treadmillInclineDescription(incline: TreadmillIncline) =
    formatUs("초기 경사각 %.2f° · 트레드밀 설정 경사 %.2f%%", incline.initialAngleDegrees, incline.settingPct)

internal fun formatPredictionValues(speed: Double?, grade: Double?, cadence: Double?): String {
    val speedLabel = speed?.let(::speedAndPace) ?: "[—km/h,—/km]"
    val gradeLabel = grade?.let(::formatReplayNumber) ?: "—"
    val cadenceLabel = cadence?.let { formatUs("%.0f", it) } ?: "—"
    return "$speedLabel,[$gradeLabel%],[${cadenceLabel}rpm]"
}

internal fun strideMotionDescription(motion: StrideMotion): String = formatUs(
    "한 발 주기 %.3f초 · 수평 %.2fm · 수직 %+.2fm",
    motion.periodSeconds, motion.horizontalMetres, motion.verticalMetres,
)

private fun speedAndPace(kmh: Double): String {
    val pace = if (kmh > 0.0) {
        val seconds = (3600.0 / kmh).roundToLong()
        formatUs("%d:%02d", seconds / 60, seconds % 60)
    } else "—"
    return "[${formatReplayNumber(kmh)}km/h,$pace/km]"
}

private fun formatReplayNumber(value: Double) = formatUs("%.2f", value).trimEnd('0').trimEnd('.')

@Composable
private fun ReplayPlot(
    series: SpeedReplaySeries,
    replay: TrainingSpeedReplay,
    speedRange: ClosedFloatingPointRange<Double>,
    position: Double,
) {
    val color = MaterialTheme.colorScheme.primary
    val outline = MaterialTheme.colorScheme.outline
    val cursor = MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.fillMaxWidth().height(48.dp)) {
        val inset = 2.dp.toPx()
        fun x(seconds: Double) = (seconds / replay.durationSeconds * size.width).toFloat()
        fun y(speed: Double) = size.height - inset - ((speed - speedRange.start) /
            (speedRange.endInclusive - speedRange.start) * (size.height - 2 * inset)).toFloat()
        val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))
        replay.referenceKmh?.let { reference ->
            drawLine(outline, Offset(0f, y(reference)), Offset(size.width, y(reference)), pathEffect = dash)
        }
        replay.targets.forEachIndexed { index, target ->
            val speed = target.speedKmh ?: return@forEachIndexed
            val end = replay.targets.getOrNull(index + 1)?.seconds ?: replay.durationSeconds
            drawLine(outline, Offset(x(target.seconds), y(speed)), Offset(x(end), y(speed)), pathEffect = dash)
        }
        val cursorX = x(position)
        drawLine(cursor, Offset(cursorX, 0f), Offset(cursorX, size.height), strokeWidth = 2.dp.toPx())
        var previous: Offset? = null
        for (point in series.points) {
            val next = point.speedKmh?.let { Offset(x(point.seconds), y(it)) }
            if (next != null) {
                val start = previous
                if (start != null) drawLine(color, start, next, strokeWidth = 1.5.dp.toPx())
                else drawCircle(color, radius = 1.5.dp.toPx(), center = next)
            }
            previous = next
        }
    }
}
