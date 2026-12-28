package com.openrunpod.data

import com.openrunpod.ui.localized

import java.io.File

fun RunningSample.Companion.read(dir: File): List<RunningSample> {
    val file = File(dir, RunningSample.FILE)
    if (!file.exists()) return emptyList()
    return file.useLines { lines ->
        lines
            .drop(1)
            .map { line ->
                val c = line.split(',')
                require(c.size >= 8) { localized("러닝 지표 파일의 형식이 올바르지 않습니다.", "Invalid running metrics file.") }
                RunningSample(
                    c[0].toLong(),
                    c[1].toDouble(),
                    c[2].toDouble(),
                    c[3].toDouble(),
                    c[4].toDouble(),
                    c[5].toDoubleOrNull(),
                    c[6].toDoubleOrNull(),
                    c[7].toDoubleOrNull(),
                    c.getOrNull(8)?.toDoubleOrNull(),
                )
            }.toList()
    }
}
