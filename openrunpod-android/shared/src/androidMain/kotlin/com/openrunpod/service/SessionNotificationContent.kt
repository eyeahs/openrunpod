package com.openrunpod.service

import com.openrunpod.pipeline.LiveState
import java.util.Locale

internal data class SessionNotificationContent(
    val title: String,
    val summary: String,
    val details: String,
)

/** 알림의 접힌 보기와 펼친 보기에서 같은 측정값을 사용한다. */
internal fun sessionNotificationContent(
    connected: Boolean,
    status: String,
    live: LiveState,
): SessionNotificationContent {
    fun number(
        value: Double?,
        pattern: String,
    ): String = value?.takeIf { connected && it.isFinite() }?.let { String.format(Locale.US, pattern, it) } ?: "—"

    fun speed(mps: Double?) = "${number(mps?.times(3.6), "%.2f")} km/h"

    val ready = live.mlTemporalSeconds == 8
    val primary = speed(live.mlMps.takeIf { ready })
    val grade = "경사 ${number(live.mlGradePct.takeIf { ready }, "%.1f")}%"
    val cadence = "${number(live.cadenceSpm, "%.0f")} spm"
    val activity =
        when {
            live.workoutRawSession != null -> "기록 중"
            else -> "기록 안 함"
        }
    val details =
        buildList {
            add("$activity · $status")
            add("$grade · 케이던스 $cadence")
            add("걸음 ${live.strides} · 패킷 유실 ${live.lostPackets}")
        }.joinToString("\n")
    return SessionNotificationContent("OpenRunPod · $primary", "$grade · $cadence · $activity", details)
}
