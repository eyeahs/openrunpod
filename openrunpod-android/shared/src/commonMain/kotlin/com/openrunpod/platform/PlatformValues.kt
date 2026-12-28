package com.openrunpod.platform

import kotlin.math.PI

internal expect fun usesKorean(): Boolean
internal expect fun formatUs(pattern: String, vararg arguments: Any?): String
internal expect fun plainDecimal(value: Double): String

/** All Android sensor and BLE timestamps use the same monotonic time base. */
internal expect fun elapsedRealtimeMs(): Long

internal fun toRadians(degrees: Double): Double = degrees * (PI / 180.0)
internal fun toDegrees(radians: Double): Double = radians * (180.0 / PI)

internal expect fun localArchiveDate(): String
internal expect fun formatSessionStart(epochMs: Long): String
