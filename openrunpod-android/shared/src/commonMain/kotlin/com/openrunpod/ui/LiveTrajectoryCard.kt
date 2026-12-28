@file:Suppress("ktlint:standard:function-naming")

package com.openrunpod.ui

import com.openrunpod.platform.formatUs
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.openrunpod.algo.StridePlotBounds
import com.openrunpod.algo.StrideTrajectory
import kotlin.math.ceil

internal fun motionAxisLimitCm(peakMetres: Double): Int =
    ceil((peakMetres - 1e-9) / 0.10).toInt().coerceAtLeast(1) * 10

@Composable
internal fun LiveTrajectoryCard(trajectories: List<StrideTrajectory>, bounds: StridePlotBounds) {
    val minX = -motionAxisLimitCm(-bounds.minX) / 100.0
    val maxX = motionAxisLimitCm(bounds.maxX) / 100.0
    val minZ = -motionAxisLimitCm(-bounds.minZ) / 100.0
    val maxZ = motionAxisLimitCm(bounds.maxZ) / 100.0
    val plot = MaterialTheme.colorScheme.surface
    val grid = MaterialTheme.colorScheme.outlineVariant
    val baseline = MaterialTheme.colorScheme.outline
    val latest = MaterialTheme.colorScheme.primary
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val stepUnit = if (trajectories.size == 1) "step" else "steps"
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(localized("발 궤적", "Foot path"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(localized("최근 ${trajectories.size}걸음", "Last ${trajectories.size} $stepUnit"), style = MaterialTheme.typography.labelMedium)
                TipPopup(
                    title = localized("발 궤적", "Foot path"),
                    text = localized("벨트 기준 옆면에서 본 추정 궤적입니다. 걸음이 확정되면 각 걸음의 전진 방향을 ", "Estimated side view relative to the belt. Each confirmed step is aligned in the forward direction. ") +
                        localized("맞춰서 표시합니다. 원점은 고정되고, 최신 궤적은 강조색으로 표시됩니다.", "The origin stays fixed and the latest path is highlighted."),
                )
            }
            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .background(plot)
                    .clipToBounds()
                    .semantics { contentDescription = localized("최근 ${trajectories.size}걸음의 발 추정 궤적. 최신 걸음은 강조색.", "Estimated foot paths for the last ${trajectories.size} $stepUnit. Latest step highlighted.") },
            ) {
                val padding = 12.dp.toPx()
                val width = size.width - 2 * padding
                val height = size.height - 2 * padding
                if (width <= 0f || height <= 0f) return@Canvas

                val origin = Offset(padding + 0.15f * width, padding + 0.75f * height)
                val scale = minOf(
                    (origin.x - padding) / -minX,
                    (size.width - padding - origin.x) / maxX,
                    (origin.y - padding) / maxZ,
                    (size.height - padding - origin.y) / -minZ,
                )

                fun project(
                    x: Double,
                    z: Double,
                ) = Offset(
                    origin.x + (x * scale).toFloat(),
                    origin.y - (z * scale).toFloat(),
                )
                for (tick in 0..4) {
                    val x = minX + (maxX - minX) * tick / 4.0
                    val z = minZ + (maxZ - minZ) * tick / 4.0
                    drawLine(grid, project(x, minZ), project(x, maxZ))
                    drawLine(grid, project(minX, z), project(maxX, z))
                }
                drawLine(baseline, project(minX, 0.0), project(maxX, 0.0))
                drawLine(baseline, project(0.0, minZ), project(0.0, maxZ))
                val count = trajectories.sumOf { maxOf(0, it.points.size - 1) }
                var segment = 0
                trajectories.forEach { trajectory ->
                    trajectory.points.zipWithNext().forEach { (start, end) ->
                        segment++
                        val freshness = segment.toFloat() / maxOf(1, count)
                        drawLine(
                            lerp(baseline, latest, freshness),
                            project(start.x, start.z),
                            project(end.x, end.z),
                            strokeWidth = 2.5.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }
                }
                trajectories
                    .lastOrNull()
                    ?.points
                    ?.lastOrNull()
                    ?.let { drawCircle(latest, 4.dp.toPx(), project(it.x, it.z)) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatUs(localized("전진 %.0f~%.0f cm", "Forward %.0f–%.0f cm"), minX * 100, maxX * 100), style = MaterialTheme.typography.labelSmall)
                Text(formatUs(localized("높이 %.0f~%.0f cm", "Height %.0f–%.0f cm"), minZ * 100, maxZ * 100), style = MaterialTheme.typography.labelSmall)
            }
            if (trajectories.isEmpty()) {
                Text(localized("걸음을 감지하면 표시됩니다.", "Appears when steps are detected."), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
