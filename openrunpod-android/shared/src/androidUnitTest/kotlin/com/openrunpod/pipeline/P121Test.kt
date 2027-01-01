package com.openrunpod.pipeline

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class P121Test {
    @Test fun matchesPcCorrectionAndFallsBackWithOneImpact() {
        val model = P121(File("../app/src/main/assets/p121.bin").readBytes())
        val buffer = P121.Buffer()
        val samples = ShortArray(6904 * 6) { i ->
            ((i / 6) * (i % 6 + 1) * 31 % 20000 - 10000).toShort()
        }
        for (i in 0 until 6904) buffer.push(samples, i * 6, 1.0 / 863)
        val window = requireNotNull(buffer.snapshot(0.0))
        val input = FloatArray(8 * 12 * 416)
        for (i in 0 until 3328) for (axis in 0..5) {
            input[(i / 416 * 12 + axis) * 416 + i % 416] = samples[i * 6904 / 3328 * 6 + axis] / 32768f
        }
        val times = floatArrayOf(100f, 400f, 400f, 700f, 700f, 1000f)
        assertEquals(9.993160118830632, model.correct(10.0, input, times, window), 1e-6)
        assertEquals(10.0, model.correct(10.0, input, times.copyOf(2), window), 0.0)
    }
}
