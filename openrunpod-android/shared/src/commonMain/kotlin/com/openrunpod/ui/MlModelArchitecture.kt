package com.openrunpod.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A single reading-order diagram of the two deployed inference paths. */
@Composable
internal fun MlModelArchitecture() {
    val colors = MaterialTheme.colorScheme
    val speed = colors.primary
    val grade = colors.tertiary
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        ModelNode(
            localized("최근 8초 IMU", "Last 8 s of IMU data"),
            localized("6축 + 포화 마스크\n8 × 12 × 416", "6 axes + saturation mask\n8 × 12 × 416"),
            colors.onSurfaceVariant,
            colors.surfaceVariant,
        )
        Canvas(Modifier.fillMaxWidth().height(25.dp)) {
            val center = size.width / 2
            val left = size.width / 4
            val right = size.width * 3 / 4
            val mid = size.height / 2
            val stroke = 1.5.dp.toPx()
            drawLine(colors.onSurfaceVariant, Offset(center, 0f), Offset(center, mid), stroke)
            drawLine(speed, Offset(center, mid), Offset(left, mid), stroke)
            drawLine(grade, Offset(center, mid), Offset(right, mid), stroke)
            for ((x, color) in listOf(left to speed, right to grade)) {
                drawLine(color, Offset(x, mid), Offset(x, size.height), stroke)
                drawLine(color, Offset(x - 4.dp.toPx(), size.height - 5.dp.toPx()), Offset(x, size.height), stroke)
                drawLine(color, Offset(x + 4.dp.toPx(), size.height - 5.dp.toPx()), Offset(x, size.height), stroke)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                ModelNode("P121", localized("속도 모델", "Speed model"), speed, colors.primaryContainer, colors.onPrimaryContainer)
                ModelArrow(speed)
                ModelNode("CNN + TCN-B", localized("커널 3·7·15 · Haar\n32차원 잔차 융합", "Kernels 3·7·15 · Haar\n32D residual fusion"), speed, colors.surface)
                ModelArrow(speed)
                ModelNode("Mamba v1 × 2", localized("125ms·1초 토큰\n폭 48 · 상태 16", "125 ms · 1 s tokens\nWidth 48 · State 16"), speed, colors.surface)
                ModelArrow(speed)
                ModelNode("Fast / Slow GRU", localized("48 / 24 · 이력 속도", "48 / 24 · Speed history"), speed, colors.surface)
                ModelArrow(speed)
                ModelNode(localized("로컬 속도 혼합", "Local blend"), localized("10 km/h 미만 2초\n그 이상 4초 · 40%", "2 s below 10 km/h\n4 s otherwise · 40%"), speed, colors.surface)
                ModelArrow(speed)
                ModelNode(localized("이력 보정", "History correction"), localized("최대 56초 IMU 요약\nFiLM", "Up to 56 s of IMU data\nFiLM"), speed, colors.surface)
                ModelArrow(speed)
                ModelNode(localized("물리 속도 혼합", "Physics blend"), localized("주기별 TCN · 신뢰도\n2주기 미만은 이력 보정", "Cycle TCN · Confidence\nHistory for <2 cycles"), speed, colors.surface)
                ModelArrow(speed)
                ModelNode(localized("속도 보정", "Speed correction"), localized("보조 주기 검출과 혼합\n전환 시 로컬 속도 반영", "Blend extra cycles\nLocal speed on changes"), speed, colors.surface)
                ModelArrow(speed)
                ModelNode(localized("P66 추세 보정", "P66 trend"), localized("주파수 대역별 GRU\n주기별 속도와 신뢰도", "GRU per band\nCycle speed and confidence"), speed, colors.surface)
                ModelArrow(speed)
                ModelNode("P121", localized("원본 착지 신호 · 최근 3회 평균", "Native impacts · Last three average"), speed, colors.surface)
                ModelArrow(speed)
                ModelNode(localized("속도", "Speed"), "km/h", speed, colors.primaryContainer, colors.onPrimaryContainer)
            }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                ModelNode("E23-B4", localized("경사 모델", "Grade model"), grade, colors.tertiaryContainer, colors.onTertiaryContainer)
                ModelArrow(grade)
                ModelNode("Multiscale CNN", localized("커널 3·7·15\nHaar 특징", "Kernels 3·7·15\nHaar features"), grade, colors.surface)
                ModelArrow(grade)
                ModelNode("Fast / Slow GRU", localized("48 / 24\n시간적 특징", "48 / 24\nTemporal features"), grade, colors.surface)
                ModelArrow(grade)
                ModelNode(localized("물리 특징 융합", "Physics fusion"), localized("IMU 물리 특징 52개\n속도와 기본 경사", "52 IMU features\nSpeed and base grade"), grade, colors.surface)
                ModelArrow(grade)
                ModelNode(localized("경사 읽기층", "Grade readout"), localized("잔차 경사 보정", "Residual correction"), grade, colors.surface)
                ModelArrow(grade)
                ModelNode(localized("설정 경사", "Grade setting"), "%", grade, colors.tertiaryContainer, colors.onTertiaryContainer)
            }
        }
        Text(
            localized("1초마다 속도와 경사 갱신", "Updates speed and grade every second"),
            modifier = Modifier.padding(top = 10.dp),
            color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ModelNode(
    title: String,
    detail: String,
    accent: Color,
    background: Color,
    foreground: Color? = null,
) {
    val shape = RoundedCornerShape(9.dp)
    Box(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).background(background, shape)
            .border(1.dp, accent.copy(alpha = .55f), shape).padding(horizontal = 5.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, color = foreground ?: accent, fontSize = 12.sp, lineHeight = 15.sp,
                fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            Text(detail, color = foreground ?: MaterialTheme.colorScheme.onSurface, fontSize = 10.sp,
                lineHeight = 13.sp, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun ModelArrow(color: Color) {
    Canvas(Modifier.fillMaxWidth().height(12.dp)) {
        val center = size.width / 2
        val stroke = 1.5.dp.toPx()
        drawLine(color, Offset(center, 0f), Offset(center, size.height - 1.dp.toPx()), stroke)
        drawLine(color, Offset(center - 3.dp.toPx(), size.height - 5.dp.toPx()),
            Offset(center, size.height - 1.dp.toPx()), stroke)
        drawLine(color, Offset(center + 3.dp.toPx(), size.height - 5.dp.toPx()),
            Offset(center, size.height - 1.dp.toPx()), stroke)
    }
}
