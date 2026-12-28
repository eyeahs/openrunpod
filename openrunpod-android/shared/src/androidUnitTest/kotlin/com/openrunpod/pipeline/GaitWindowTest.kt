package com.openrunpod.pipeline

import com.openrunpod.ml.MotionLabel
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GaitWindowTest {
    private val window = GaitWindow()
    private val dt = 1.0 / 832

    @Test fun firstWindowAndHopPreserveAxisAndMaskOrder() {
        val axes = shortArrayOf(0, 1, -2, 3, -4, 5)
        repeat(3327) { assertNull(window.push(axes, 0, dt)) }
        axes[0] = Short.MAX_VALUE
        val first = checkNotNull(window.push(axes, 0, dt))
        assertEquals(12 * 1664, first.size)
        assertEquals(-2f / 32768, first[2 * 1664], 0f)
        assertEquals(0f, first[6 * 1664], 0f)
        assertEquals(1f, first[7 * 1664 - 1], 0f)
        assertEquals(0.5f, first[1663], 0f)
        axes[0] = 0
        repeat(415) { assertNull(window.push(axes, 0, dt)) }
        val next = checkNotNull(window.push(axes, 0, dt))
        assertEquals(1f, next[7 * 1664 - 1 - 208], 0f)
        assertEquals(0f, next[7 * 1664 - 1], 0f)
    }

    @Test fun resetDropsPartialCellsAndFullHistory() {
        val axes = ShortArray(6)
        repeat(3327) { assertNull(window.push(axes, 0, dt)) }
        window.reset()
        repeat(3327) { assertNull(window.push(axes, 0, dt)) }
        assertNotNull(window.push(axes, 0, dt))
        window.reset()
        repeat(416) { assertNull(window.push(axes, 0, dt)) }
    }

    @Test fun consecutiveConfidenceAndDirectionChanges() {
        val decision = GaitDecision("111")
        val walk = floatArrayOf(0.70f, 0.3f, 0f)
        val run = floatArrayOf(0f, 1f, 0f)
        decision.accept(walk)
        assertEquals("판정 대기 중", decision.title(null))
        decision.accept(walk)
        assertEquals("걷기", decision.title(null))
        decision.accept(run)
        assertEquals("판정 대기 중", decision.title(null))
        decision.accept(run)
        assertEquals("달리기", decision.title(null))
        decision.accept(floatArrayOf(0.31f, 0.69f, 0f))
        assertEquals("판정 대기 중", decision.title(null))
        decision.accept(run)
        decision.reset()
        decision.accept(run)
        assertEquals("판정 대기 중", decision.title(null))
    }

    @Test fun missingClassesAndStationaryPrecedence() {
        for (support in listOf("100", "010", "001", "110", "011", "101", "111")) {
            val decision = GaitDecision(support)
            assertEquals("판정 대기 중", decision.title(MotionLabel.StairsUp))
            val index = support.indexOf('1')
            repeat(2) { decision.accept(FloatArray(3) { if (it == index) 1f else 0f }) }
            assertEquals("정지", decision.title(MotionLabel.Stationary))
            if (support == "001") {
                assertEquals("스텝밀", decision.title(MotionLabel.StairsUp))
                assertEquals("판정 대기 중", decision.title(null))
                assertEquals("판정 대기 중", decision.title(MotionLabel.Running))
            } else {
                if (support[0] == '0') assertEquals("달리기", decision.title(MotionLabel.Walking))
                if (support[1] == '0') assertEquals("걷기", decision.title(MotionLabel.Running))
                if (support[2] == '0') {
                    val expected = if (support[0] == '1') "걷기" else "달리기"
                    assertEquals(expected, decision.title(MotionLabel.StairsUp))
                }
            }
            decision.reset()
            assertEquals("판정 대기 중", decision.title(MotionLabel.StairsUp))
            decision.accept(FloatArray(3) { if (it == index) 1f else 0f })
            assertEquals("판정 대기 중", decision.title(MotionLabel.StairsUp))
        }
        assertThrows(IllegalArgumentException::class.java) { GaitDecision("000") }
    }

    @Test fun replayExportFixtureFromRawCapture() {
        val capture = System.getenv("OPENRUNPOD_GAIT_CAPTURE")
        org.junit.Assume.assumeTrue(!capture.isNullOrBlank())
        val fixture = File("../app/src/main/assets/gait-check.bin").readBytes()
        val expected = ByteBuffer.wrap(fixture).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val first = File(capture, "raw_all.csv").bufferedReader().useLines { lines ->
            lines.drop(1).firstNotNullOf { line ->
                val row = line.split(',')
                window.push(ShortArray(6) { row[it + 1].toShort() }, 0, row[7].toDouble())
            }
        }
        assertArrayEquals(FloatArray(first.size) { expected.get() }, first, 0f)
    }
}
