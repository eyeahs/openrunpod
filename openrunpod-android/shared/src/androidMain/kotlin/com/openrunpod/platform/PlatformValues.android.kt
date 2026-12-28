package com.openrunpod.platform

import android.os.SystemClock
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal actual fun usesKorean(): Boolean = Locale.getDefault().language == "ko"

internal actual fun formatUs(pattern: String, vararg arguments: Any?): String =
    String.format(Locale.US, pattern, *arguments)

internal actual fun plainDecimal(value: Double): String = value.toBigDecimal().stripTrailingZeros().toPlainString()

internal actual fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()

internal actual fun localArchiveDate(): String = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE)

internal actual fun formatSessionStart(epochMs: Long): String =
    DateTimeFormatter.ofPattern(if (usesKorean()) "M월 d일 H시 mm분" else "MMM d, HH:mm", Locale.getDefault())
        .withZone(java.time.ZoneId.systemDefault())
        .format(java.time.Instant.ofEpochMilli(epochMs))
