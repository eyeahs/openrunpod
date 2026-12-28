package com.openrunpod.ui

import com.openrunpod.algo.Vec3
import com.openrunpod.platform.toDegrees
import kotlin.math.acos
import kotlin.math.roundToInt

// XIAO nRF52840 Sense. Seeed KiCad U3 placement and LSM6DS3TR-C datasheet figure 1.
// Hold the board with the components facing you and the USB port at the top.
internal enum class PodFace(val label: String, val landmark: String, val up: Vec3, val instruction: String) {
    Z_UP("+Z", "칩 면", Vec3.EZ, "칩 면이 위로 보이게 포드를 눕히세요."),
    X_UP("+X", "USB 반대쪽", Vec3(1.0, 0.0, 0.0), "포드를 세워 USB 반대쪽을 위로 향하게 하세요."),
    Y_UP("+Y", "Studio 글자 쪽", Vec3(0.0, 1.0, 0.0), "포드를 옆으로 세워 Studio 글자 쪽을 위로 향하게 하세요."),
    Z_DOWN("−Z", "칩 반대면", Vec3(0.0, 0.0, -1.0), "포드를 뒤집어 칩 반대면이 위로 오게 하세요."),
    X_DOWN("−X", "USB 단자 쪽", Vec3(-1.0, 0.0, 0.0), "포드를 세워 USB 단자가 위를 향하게 하세요."),
    Y_DOWN("−Y", "Seeed 글자 쪽", Vec3(0.0, -1.0, 0.0), "포드를 옆으로 세워 Seeed 글자 쪽을 위로 향하게 하세요."),
    ;

    companion object {
        fun nearest(up: Vec3): PodFace = entries.maxBy { up.dot(it.up) }
    }
}

internal data class PodTurn(val target: PodFace, val degrees: Int) {
    val targetUp get() = target.up
}

// Use supported faces as endpoints, varying the axis and direction across turns.
private val turnTargets = listOf(
    PodFace.X_DOWN, PodFace.Y_DOWN, PodFace.Z_UP, PodFace.X_UP,
    PodFace.Y_UP, PodFace.Z_DOWN, PodFace.X_DOWN, PodFace.Y_UP,
    PodFace.Z_UP, PodFace.Y_DOWN, PodFace.X_UP, PodFace.Z_DOWN,
    PodFace.Y_DOWN, PodFace.X_DOWN, PodFace.Z_UP, PodFace.Y_UP,
)

internal fun guidedPodTurn(restingUp: Vec3, rotations: Int): PodTurn =
    turnTargets.indices.asSequence().map { offset ->
        val face = turnTargets[(rotations + offset) % turnTargets.size]
        val degrees = toDegrees(acos(restingUp.dot(face.up).coerceIn(-1.0, 1.0))).roundToInt()
        PodTurn(face, degrees)
    }.first { it.degrees in 45..135 }
