package com.openrunpod.service

import com.openrunpod.ui.localized

import com.openrunpod.pipeline.LiveState
import java.util.Locale

internal data class SessionNotificationContent(
    val title: String,
    val summary: String,
    val details: String,
)

/** Use the same readings in the collapsed and expanded notification. */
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
    val grade = localized("경사", "Grade") + " ${number(live.mlGradePct.takeIf { ready }, "%.1f")}%"
    val cadence = "${number(live.cadenceSpm, "%.0f")} spm"
    val activity =
        when {
            live.workoutRawSession != null -> localized("기록 중", "Recording")
            else -> localized("기록 안 함", "Idle")
        }
    val details =
        buildList {
            add("$activity · $status")
            add(localized("$grade · 케이던스 $cadence", "$grade · Cadence $cadence"))
            add(localized("걸음 ${live.strides} · 패킷 유실 ${live.lostPackets}", "Steps ${live.strides} · Lost packets ${live.lostPackets}"))
        }.joinToString("\n")
    return SessionNotificationContent("OpenRunPod · $primary", "$grade · $cadence · $activity", details)
}
